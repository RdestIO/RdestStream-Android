package info.dvkr.screenstream.common.module

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.notification.NotificationHelper
import org.koin.android.ext.android.inject
import java.util.UUID

public abstract class StreamingModuleService : Service() {

    protected abstract val notificationIdForeground: Int
    protected abstract val notificationIdError: Int

    protected val streamingModuleManager: StreamingModuleManager by inject(mode = LazyThreadSafetyMode.NONE)
    protected val notificationHelper: NotificationHelper by inject(mode = LazyThreadSafetyMode.NONE)

    protected val processedIntents: MutableSet<String> = mutableSetOf()

    private val foregroundRelease = ForegroundRelease()

    @Volatile
    private var lastStartId = 0

    @Suppress("RedundantVisibilityModifier")
    protected companion object {
        public const val INTENT_ID: String = "info.dvkr.screenstream.intent.ID"

        public fun Intent.addIntentId(): Intent = putExtra(INTENT_ID, UUID.randomUUID().toString())
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        XLog.d(getLog("onCreate"))
    }

    override fun onDestroy() {
        foregroundRelease.destroyed()
        stopForegroundNow()
        hideErrorNotification()
        super.onDestroy()
    }

    /**
     * True while something the service hosts needs the process even once the module lets go: a local recording, until its last file is
     * final. [stopForeground] and [stopSelfWhenReleased] then wait for [onForegroundHoldReleased]. Any thread.
     */
    protected open fun isForegroundHeld(): Boolean = false

    /** The hold has ended: leaves the foreground and stops the service if either waited for it. Main thread. */
    protected fun onForegroundHoldReleased() {
        foregroundRelease.released(
            stopForeground = {
                XLog.i(getLog("onForegroundHoldReleased", "stopForeground"))
                stopForegroundNow()
            },
            stopSelf = {
                // A start sent since the last one this service handled keeps it.
                val stopped = stopSelfResult(lastStartId)
                XLog.i(getLog("onForegroundHoldReleased", "stopSelfResult($lastStartId): $stopped"))
            }
        )
    }

    /** First thing in onStartCommand. */
    protected fun onStartReceived(startId: Int) {
        lastStartId = startId
    }

    /** The active module took an intent: a stopSelf waiting for the hold no longer applies. */
    protected fun onModuleIntent() {
        foregroundRelease.inUse()
    }

    /** stopSelf, or stopSelfResult with the last start once the hold has ended. Main thread. */
    public fun stopSelfWhenReleased() {
        if (foregroundRelease.stopSelf(::isForegroundHeld) { stopSelf() }.not()) XLog.i(getLog("stopSelfWhenReleased", "Held"))
    }

    /** stopSelf([startId]), or stopSelfResult with the last start once the hold has ended. Main thread. */
    protected fun stopSelfWhenReleased(startId: Int) {
        if (foregroundRelease.stopSelf(::isForegroundHeld) { stopSelf(startId) }.not())
            XLog.i(getLog("stopSelfWhenReleased", "Held, startId: $startId"))
    }

    protected fun isDuplicateIntent(intent: Intent): Boolean {
        val id = intent.getStringExtra(INTENT_ID)
        return when {
            id == null -> {
                XLog.w(getLog("isDuplicateIntent", "No intent ID provided"))
                false
            }
            processedIntents.contains(id) -> {
                XLog.w(getLog("isDuplicateIntent", "Duplicate intent ID: $id"))
                true
            }
            else -> {
                processedIntents.add(id)
                false
            }
        }
    }

    @SuppressLint("InlinedApi")
    protected fun startForeground(stopIntent: Intent, serviceType: Int) {
        val notification = notificationHelper.createForegroundNotification(this, stopIntent)
        startForeground(notification, serviceType)
    }

    /** A stopForeground still waiting for the hold no longer applies. */
    @SuppressLint("InlinedApi")
    protected fun startForeground(notification: Notification, serviceType: Int) {
        foregroundRelease.startForeground { ServiceCompat.startForeground(this, notificationIdForeground, notification, serviceType) }
    }

    /**
     * Re-emits the foreground notification on the SAME id, which updates it in place. Used by the
     * modules to switch the content text between streaming and reconnecting. Calling it on a path
     * where the service is not in foreground would leave a sticky ongoing notification behind, so the
     * module services gate it on an active session (see setReconnecting).
     */
    protected fun updateForegroundNotification(stopIntent: Intent, reconnecting: Boolean) {
        XLog.d(getLog("updateForegroundNotification", "reconnecting: $reconnecting"))

        val notification = notificationHelper.createForegroundNotification(this, stopIntent, reconnecting)
        notificationHelper.showNotification(notificationIdForeground, notification)
    }

    /** Leaves the foreground now, or once the hold has ended ([isForegroundHeld]). */
    public fun stopForeground() {
        if (foregroundRelease.stopForeground(::isForegroundHeld, ::stopForegroundNow).not()) XLog.i(getLog("stopForeground", "Held"))
    }

    private fun stopForegroundNow() {
        XLog.d(getLog("stopForeground"))

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    protected fun showErrorNotification(message: String, recoverIntent: Intent?) {
        hideErrorNotification()

        if (notificationHelper.notificationPermissionGranted(this).not()) {
            XLog.e(getLog("showErrorNotification", "No permission granted. Ignoring."))
            return
        }

        if (notificationHelper.errorNotificationsEnabled().not()) {
            XLog.e(getLog("showErrorNotification", "Notifications disabled. Ignoring."))
            return
        }

        val notification = notificationHelper.getErrorNotification(this, message, recoverIntent)
        notificationHelper.showNotification(notificationIdError, notification)
    }

    public fun hideErrorNotification() {
        XLog.d(getLog("hideErrorNotification"))

        notificationHelper.cancelNotification(notificationIdError)
    }
}
