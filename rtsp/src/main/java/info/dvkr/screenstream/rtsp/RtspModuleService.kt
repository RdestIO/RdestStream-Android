package info.dvkr.screenstream.rtsp

import android.app.ActivityManager
import android.app.Notification
import android.content.Context
import android.content.Intent
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleService
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.holdsForeground
import info.dvkr.screenstream.rtsp.internal.RtspEvent
import info.dvkr.screenstream.rtsp.ui.RtspError
import info.dvkr.screenstream.rtsp.ui.isStartupPolicyError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.android.inject

public class RtspModuleService : StreamingModuleService() {

    internal companion object {
        internal fun getIntent(context: Context): Intent = Intent(context, RtspModuleService::class.java).addIntentId()

        internal fun startService(context: Context, intent: Intent) {
            XLog.d(getLog("RtspModuleService.startService", "Run intent: ${intent.extras}"))
            val importance = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
            XLog.i(getLog("RtspModuleService.startService", "RunningAppProcessInfo.importance: $importance"))
            context.startService(intent)
        }

        internal fun dispatchProjectionIntent(context: Context, startAttemptId: String, permissionIntent: Intent) {
            val intent = RtspEvent.Intentable.StartProjection(startAttemptId, permissionIntent).toIntent(context)
            XLog.d(getLog("RtspModuleService.dispatchProjectionIntent", "Run intent: ${intent.extras}"))
            val importance = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
            XLog.i(getLog("RtspModuleService.dispatchProjectionIntent", "RunningAppProcessInfo.importance: $importance"))
            XLog.i(getLog("RtspModuleService.dispatchProjectionIntent", "SP_TRACE route=service_cached_permission stage=service_command startAttemptId=$startAttemptId importance=$importance"))
            context.startService(intent)
        }
    }

    override val notificationIdForeground: Int = 300
    override val notificationIdError: Int = 310

    private val rtspStreamingModule: RtspStreamingModule by inject(RtspKoinQualifier, LazyThreadSafetyMode.NONE)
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
            XLog.e(
                getLog("onStartCommand"),
                IllegalArgumentException("RtspModuleService.onStartCommand: intent = null. Stop self, startId: $startId")
            )
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        XLog.d(getLog("onStartCommand", "RtspModuleService.INTENT_ID: ${intent.getStringExtra(INTENT_ID)}"))

        val rtspEvent = RtspEvent.Intentable.fromIntent(intent) ?: run {
            XLog.e(
                getLog("onStartCommand"),
                IllegalArgumentException("RtspModuleService.onStartCommand: RtspEvent = null, startId: $startId")
            )
            return START_NOT_STICKY
        }
        XLog.d(getLog("onStartCommand", "RtspEvent: $rtspEvent, startId: $startId"))

        val shouldDedupe = rtspEvent is RtspEvent.Intentable.StartService
        if (shouldDedupe && isDuplicateIntent(intent)) {
            XLog.i(getLog("onStartCommand", "Duplicate intent for $rtspEvent. Ignoring. startId: $startId"))
            return START_NOT_STICKY
        }

        if ((flags and START_FLAG_REDELIVERY) != 0) {
            XLog.e(
                getLog("onStartCommand"),
                IllegalArgumentException("RtspModuleService.onStartCommand: redelivered intent, RtspEvent: $rtspEvent, startId: $startId, $intent")
            )
            return START_NOT_STICKY
        }

        if (streamingModuleManager.isActive(RtspStreamingModule.Id)) {
            onModuleIntent()
            when (rtspEvent) {
                is RtspEvent.Intentable.StartService -> rtspStreamingModule.onServiceStart(this, rtspEvent.token)
                is RtspEvent.Intentable.StartProjection -> {
                    XLog.i(getLog("onStartCommand", "SP_TRACE route=service_cached_permission stage=service_dispatch event=StartProjection startAttemptId=${rtspEvent.startAttemptId} startId=$startId"))
                    rtspStreamingModule.startProjection(rtspEvent.startAttemptId, rtspEvent.intent)
                }
                is RtspEvent.Intentable.StopStream -> rtspStreamingModule.sendEvent(rtspEvent)
                is RtspEvent.Intentable.StopCapture -> rtspStreamingModule.sendEvent(rtspEvent)
                RtspEvent.Intentable.RecoverError -> rtspStreamingModule.sendEvent(rtspEvent)
            }
        } else {
            XLog.w(getLog("onStartCommand", "Not active module. Stop self, startId: $startId"))
            stopSelfWhenReleased(startId)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        XLog.d(getLog("onDestroy"))
        runBlocking { streamingModuleManager.stopModule(RtspStreamingModule.Id) }
        holdScope.cancel()
        super.onDestroy()
    }

    /** [captureOnly]: only a recording holds the capture, see [setCaptureOnly]. */
    @Throws(IllegalStateException::class)
    internal fun startForeground(fgsType: Int, captureOnly: Boolean = false) {
        XLog.d(
            getLog(
                "startForeground",
                "fgsType=$fgsType captureOnly=$captureOnly notificationPermissionGranted=${notificationHelper.notificationPermissionGranted(this)} " +
                        "foregroundNotificationsEnabled=${notificationHelper.foregroundNotificationsEnabled()}"
            )
        )

        if (captureOnly) {
            startForeground(captureOnlyNotification(noSound = false), fgsType)
        } else {
            startForeground(
                RtspEvent.Intentable.StopStream("RtspModuleService. User action: Notification").toIntent(this),
                fgsType
            )
        }
        captureOnlyShown = captureOnly
        noSoundShown = false
        reconnectingShown = false
    }

    private var reconnectingShown = false
    private var captureOnlyShown = false
    private var noSoundShown = false

    /**
     * Switches the foreground notification between the stream's and the record-only one, in place. Only while the
     * service is in the foreground (the capture is up). Never throws, for the same reason as [setReconnecting].
     */
    internal fun setCaptureOnly(captureOnly: Boolean, noSound: Boolean = false) {
        if (captureOnly == captureOnlyShown && (!captureOnly || noSound == noSoundShown)) return
        captureOnlyShown = captureOnly
        noSoundShown = captureOnly && noSound
        reconnectingShown = false
        XLog.i(getLog("setCaptureOnly", "$captureOnly noSound=$noSound"))
        runCatching {
            val notification = if (captureOnly) captureOnlyNotification(noSound)
            else notificationHelper.createForegroundNotification(
                this, RtspEvent.Intentable.StopStream("RtspModuleService. User action: Notification").toIntent(this)
            )
            notificationHelper.showNotification(notificationIdForeground, notification)
        }.onFailure { XLog.w(getLog("setCaptureOnly", "Failed: ${it.message}"), it) }
    }

    // The helper's notification with the recording's texts instead of its streaming ones, the static icon, and a Stop
    // that ends the recording: nothing is streamed while only a recording holds the capture. [noSound]: the recording's
    // audio track is silence (RecordingAudio.UNAVAILABLE); in record-only this is the only recording notification.
    private fun captureOnlyNotification(noSound: Boolean): Notification {
        val stopIntent = RtspEvent.Intentable.StopCapture("RtspModuleService. User action: Notification").toIntent(this)
        val notification = notificationHelper.createForegroundNotification(this, stopIntent, reconnecting = true)
        val content = if (noSound) R.string.rtsp_notification_recording_content_no_sound else R.string.rtsp_notification_recording_content
        return runCatching {
            Notification.Builder.recoverBuilder(this, notification)
                .setContentTitle(getString(R.string.rtsp_notification_recording_title))
                .setContentText(getString(content))
                .build()
        }.getOrElse {
            XLog.w(getLog("captureOnlyNotification", "Keeping the helper's texts: ${it.message}"), it)
            notification
        }
    }

    /**
     * Swaps the foreground notification text/icon between "Streaming…" and "Reconnecting…".
     *
     * Both guards are mandatory: stopStream runs its whole body even when nothing was streaming
     * ("skip" is only a log level), and stopForeground(STOP_FOREGROUND_REMOVE) removes only the
     * notification the service is currently foregrounded with - so an unconditional notify(300, …)
     * on a non-FGS path (RecoverError, Destroy, ModeChanged, StartProjectionInterrupted/Failed,
     * HandleMessageException) would leave a sticky "Streaming… Tap Stop" with a dead Stop action.
     *
     * Never throws: the caller is the RTSP-HT event loop, where an escaped exception becomes
     * HandleMessageException and wipes the cached consent Intent. WebRtcModuleService.setReconnecting
     * (phase 3) is byte-for-byte the same shape with notification id 200 and the WebRtc intent.
     */
    internal fun setReconnecting(reconnecting: Boolean, sessionActive: Boolean) {
        if (reconnecting == reconnectingShown) return
        // No reconnect without a stream; the record-only notification has no reconnecting variant.
        if (captureOnlyShown) return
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
                RtspEvent.Intentable.StopStream("RtspModuleService. User action: Notification").toIntent(this),
                reconnecting
            )
        }.onFailure { XLog.w(getLog("setReconnecting", "Failed: ${it.message}"), it) }
    }

    internal fun showErrorNotification(error: RtspError) {
        if (error is RtspError.NotificationPermissionRequired || error is RtspError.LocalNetworkPermissionRequired) return

        val startupPolicyError = error.isStartupPolicyError()
        if (error is RtspError.ServerError.AddressNotFoundException) {
            XLog.w(getLog("showErrorNotification", error.toString(this)))
        } else if (startupPolicyError) {
            XLog.i(getLog("showErrorNotification", "${error.javaClass.simpleName} ${error.cause}"))
        } else {
            XLog.e(getLog("showErrorNotification"), error)
        }

        showErrorNotification(
            message = error.toString(this),
            recoverIntent = if (startupPolicyError) null else RtspEvent.Intentable.RecoverError.toIntent(this)
        )
    }
}
