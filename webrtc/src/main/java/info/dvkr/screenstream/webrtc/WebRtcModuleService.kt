package info.dvkr.screenstream.webrtc

import android.app.ActivityManager
import android.app.Notification
import android.content.Context
import android.content.Intent
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleService
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.holdsForeground
import info.dvkr.screenstream.webrtc.internal.WebRtcEvent
import info.dvkr.screenstream.webrtc.ui.WebRtcError
import info.dvkr.screenstream.webrtc.ui.isStartupPolicyError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.android.inject

public class WebRtcModuleService : StreamingModuleService() {

    internal companion object {
        internal fun getIntent(context: Context): Intent = Intent(context, WebRtcModuleService::class.java).addIntentId()

        internal fun startService(context: Context, intent: Intent) {
            XLog.d(getLog("WebRtcModuleService.startService", "Run intent: ${intent.extras}"))
            val importance = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
            XLog.i(getLog("WebRtcModuleService.startService", "RunningAppProcessInfo.importance: $importance"))
            context.startService(intent)
        }

        internal fun dispatchProjectionIntent(context: Context, startAttemptId: String, permissionIntent: Intent) {
            val intent = WebRtcEvent.Intentable.StartProjection(startAttemptId, permissionIntent).toIntent(context)
            XLog.d(getLog("WebRtcModuleService.dispatchProjectionIntent", "Run intent: ${intent.extras}"))
            context.startService(intent)
        }
    }

    override val notificationIdForeground: Int = 200
    override val notificationIdError: Int = 210

    private val webRtcStreamingModule: WebRtcStreamingModule by inject(WebRtcKoinQualifier, LazyThreadSafetyMode.NONE)
    private val recordingController: RecordingController by inject(mode = LazyThreadSafetyMode.NONE)
    private val holdScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        recordingController.state.onEach { if (it.holdsForeground.not()) onForegroundHoldReleased() }.launchIn(holdScope)
    }

    // A local recording, until its last file is final, keeps the service, and with it the process, in the foreground.
    override fun isForegroundHeld(): Boolean = recordingController.state.value.holdsForeground

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        onStartReceived(startId)
        if (intent == null) {
            XLog.e(getLog("onStartCommand"), IllegalArgumentException("intent = null. Stop self, startId: $startId"))
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        XLog.d(getLog("onStartCommand", "WebRtcModuleService.INTENT_ID: ${intent.getStringExtra(INTENT_ID)}"))

        val webRtcEvent = WebRtcEvent.Intentable.fromIntent(intent) ?: run {
            XLog.e(getLog("onStartCommand"), IllegalArgumentException("WebRtcEvent = null, startId: $startId"))
            return START_NOT_STICKY
        }
        XLog.d(getLog("onStartCommand", "WebRtcEvent: $webRtcEvent, startId: $startId"))

        val shouldDedupe = webRtcEvent is WebRtcEvent.Intentable.StartService
        if (shouldDedupe && isDuplicateIntent(intent)) {
            XLog.i(getLog("onStartCommand", "Duplicate intent for $webRtcEvent. Ignoring. startId: $startId"))
            return START_NOT_STICKY
        }

        if ((flags and START_FLAG_REDELIVERY) != 0) {
            XLog.e(getLog("onStartCommand"), IllegalArgumentException("redelivered intent, WebRtcEvent: $webRtcEvent, startId: $startId"))
            return START_NOT_STICKY
        }

        if (streamingModuleManager.isActive(WebRtcStreamingModule.Id)) {
            onModuleIntent()
            when (webRtcEvent) {
                is WebRtcEvent.Intentable.StartService -> webRtcStreamingModule.onServiceStart(this, webRtcEvent.token)
                is WebRtcEvent.Intentable.StartProjection -> webRtcStreamingModule.startProjection(webRtcEvent.startAttemptId, webRtcEvent.intent)
                is WebRtcEvent.Intentable.StopStream -> webRtcStreamingModule.sendEvent(webRtcEvent)
                is WebRtcEvent.Intentable.StopRecording -> webRtcStreamingModule.sendEvent(webRtcEvent)
                WebRtcEvent.Intentable.RecoverError -> webRtcStreamingModule.sendEvent(webRtcEvent)
            }
        } else {
            XLog.w(getLog("onStartCommand", "Not active module. Stop self, startId: $startId"))
            stopSelfWhenReleased(startId)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        XLog.d(getLog("onDestroy"))
        runBlocking { streamingModuleManager.stopModule(WebRtcStreamingModule.Id) }
        holdScope.cancel()
        super.onDestroy()
    }

    /** [recordingOnly]: the capture runs for a local recording alone; the notification says so and Stop ends it. */
    @Throws(IllegalStateException::class)
    internal fun startForeground(fgsType: Int, recordingOnly: Boolean) {
        XLog.d(
            getLog(
                "startForeground",
                "fgsType=$fgsType recordingOnly=$recordingOnly notificationPermissionGranted=${notificationHelper.notificationPermissionGranted(this)} " +
                        "foregroundNotificationsEnabled=${notificationHelper.foregroundNotificationsEnabled()}"
            )
        )
        if (recordingOnly) {
            reconnectingShown = false
            startForeground(recordingNotification(), fgsType)
        } else {
            startForeground(WebRtcEvent.Intentable.StopStream("WebRtcModuleService. User action: Notification").toIntent(this), fgsType)
        }
    }

    /**
     * Re-emits foreground notification 200 in place when the capture outlives the stream (recording only) or a
     * stream joins a recording. Only while in the foreground, see [setReconnecting]. Must never throw.
     *
     * [noSound]: the recording's audio track is silence (RecordingAudio.UNAVAILABLE). In record-only this is the only
     * recording notification, so it carries the warning.
     */
    internal fun showForegroundNotification(recordingOnly: Boolean, noSound: Boolean = false) {
        reconnectingShown = false
        runCatching {
            if (recordingOnly) notificationHelper.showNotification(notificationIdForeground, recordingNotification(noSound))
            else updateForegroundNotification(
                WebRtcEvent.Intentable.StopStream("WebRtcModuleService. User action: Notification").toIntent(this), false
            )
        }.onFailure { XLog.w(getLog("showForegroundNotification", "Failed: ${it.message}"), it) }
    }

    // The app builds the notification; only its texts and its Stop action differ here.
    private fun recordingNotification(noSound: Boolean = false): Notification {
        val stopIntent = WebRtcEvent.Intentable.StopRecording("WebRtcModuleService. User action: Notification").toIntent(this)
        val content = if (noSound) R.string.webrtc_notification_recording_content_no_sound else R.string.webrtc_notification_recording_content
        return Notification.Builder.recoverBuilder(this, notificationHelper.createForegroundNotification(this, stopIntent))
            .setContentTitle(getString(R.string.webrtc_notification_recording_title))
            .setContentText(getString(content))
            .build()
    }

    private var reconnectingShown = false

    /**
     * Re-emits foreground notification 200 in place: the "connection lost, reconnecting" text with
     * the static small icon while reconnecting, the normal streaming text once connected.
     *
     * The guards are mandatory: the transition guard keeps notify(200, …) off the paths where the
     * state did not actually change, and stopForeground(STOP_FOREGROUND_REMOVE) removes only the
     * notification the service is currently foregrounded with - so an unconditional re-emit on a
     * non-FGS path (RecoverError, Destroy, HandleMessageException) would leave a sticky
     * "Streaming… Tap Stop" with a dead Stop action. Must never throw: it runs on the WebRTC-HT
     * event loop, where an escaped exception becomes HandleMessageException.
     *
     * Same shape as RtspModuleService.setReconnecting, with notification id 200 and the WebRtc intent.
     */
    internal fun setReconnecting(reconnecting: Boolean, sessionActive: Boolean) {
        if (reconnecting == reconnectingShown) return
        // Symmetric to the guard below: RECONNECTING with no live session means the projection is
        // already gone, so there is no foreground notification of ours to update. reconnectingShown
        // stays false, which keeps the later setReconnecting(false, ...) a no-op via the guard above.
        if (reconnecting && !sessionActive) return
        if (!reconnecting && !sessionActive) {
            reconnectingShown = false
            return
        }
        reconnectingShown = reconnecting
        runCatching {
            updateForegroundNotification(
                WebRtcEvent.Intentable.StopStream("WebRtcModuleService. User action: Notification").toIntent(this),
                reconnecting
            )
        }.onFailure { XLog.w(getLog("setReconnecting", "Failed: ${it.message}"), it) }
    }

    internal fun showErrorNotification(error: WebRtcError) {
        if (error is WebRtcError.NotificationPermissionRequired) return

        val startupPolicyError = error.isStartupPolicyError()
        if (startupPolicyError) {
            XLog.i(getLog("showErrorNotification", "${error.javaClass.simpleName} ${error.cause}"))
        } else {
            XLog.e(getLog("showErrorNotification"), error)
        }

        showErrorNotification(
            message = error.toString(this),
            recoverIntent = if (startupPolicyError) null else WebRtcEvent.Intentable.RecoverError.toIntent(this)
        )
    }
}
