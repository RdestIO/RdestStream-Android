package info.dvkr.screenstream.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.awaitLoaded
import info.dvkr.screenstream.common.ui.FloatingWindowPlace
import info.dvkr.screenstream.ui.preview.UsbGrabberPreviewFeed
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolution
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import kotlin.time.Duration.Companion.seconds

/** The grabber window's place in the settings. */
internal object UsbGrabberWindowPlacement {

    /** Null when the window was never placed. A place saved before 1.12.0 has no area ([FloatingWindowPlace.hasArea]). */
    fun savedPlace(settings: AppSettings.Data): FloatingWindowPlace? = with(settings) {
        if (usbGrabberWindowWidth <= 0) null
        else FloatingWindowPlace(usbGrabberWindowX, usbGrabberWindowY, usbGrabberWindowWidth, usbGrabberWindowAreaWidth, usbGrabberWindowAreaHeight)
    }

    fun withPlace(settings: AppSettings.Data, place: FloatingWindowPlace): AppSettings.Data = settings.copy(
        usbGrabberWindowX = place.x,
        usbGrabberWindowY = place.y,
        usbGrabberWindowWidth = place.width,
        usbGrabberWindowAreaWidth = place.areaWidth,
        usbGrabberWindowAreaHeight = place.areaHeight
    )
}

/**
 * The floating window: the USB grabber's picture in a small window over other apps, so it stays in view
 * while another app is used - an FPV picture next to a map, for instance. Shown from the full-screen preview and the
 * Stream tab, closed by its own close button, its notification, or the app's Exit.
 *
 * A service of its own rather than part of OverlayService: the floating button lives and dies by its setting, the
 * pairing and the boot, and every one of those stops would take the window with it - while the window needs no
 * server, is never brought back at boot, and must never bring back a button the user turned off. Each has its own
 * notification and its own way to close, and both can be on screen at once.
 *
 * Foreground of type connectedDevice: it holds an external USB device open while the app is in the background, as
 * the streaming services do with the grabber. Drawing over other apps needs no service type.
 *
 * One handle on the shared grabber camera ([UsbGrabberPreviewFeed]), its own: a stream or the in-app preview that
 * start or stop never touch it, and it never touches them. Asked to show while the app's preview has the camera
 * open, it joins that camera at once; the app's preview lets go of its handle only seconds after the app went to
 * the background, so the picture moves over without the camera closing in between.
 *
 * Screen off or locked: the handle is kept while the window exists - the picture is simply not visible, and comes
 * back with the screen. No wake lock is held for the window.
 *
 * Main thread only.
 */
public class PreviewWindowService : Service() {

    internal companion object {
        private const val NOTIFICATION_ID = 401
        private const val CHANNEL_WINDOW = "info.dvkr.screenstream.NOTIFICATION_CHANNEL_USB_GRABBER_WINDOW"
        private const val ACTION_SHOW = "info.dvkr.screenstream.overlay.ACTION_SHOW_USB_GRABBER_WINDOW"
        private const val ACTION_CLOSE = "info.dvkr.screenstream.overlay.ACTION_CLOSE_USB_GRABBER_WINDOW"

        // Generous: the app normally has them loaded already, and without them the window opens at its default place.
        private val SETTINGS_LOAD_TIMEOUT = 5.seconds

        // After "Full screen": the window is gone at once, its handle only after this, so the activity's preview joins
        // the open camera instead of opening it again.
        private val HANDOVER_GRACE = 3.seconds

        // A revoked "display over other apps" broadcasts nothing; the window is gone from the screen then anyway.
        private val PERMISSION_CHECK_INTERVAL = 2.seconds

        /** TYPE_APPLICATION_OVERLAY, as for the floating button. */
        internal val isSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

        /** Shows the window; a no-op while it shows. Only with the overlay permission held, from the foreground app. */
        internal fun show(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, PreviewWindowService::class.java).setAction(ACTION_SHOW)) }
                .onFailure { XLog.w(getLog("show", "Failed: ${it.message}"), it) }
        }

        /** Closes the window, if there is one. */
        internal fun close(context: Context) {
            runCatching { context.stopService(Intent(context, PreviewWindowService::class.java)) }
                .onFailure { XLog.w(getLog("close", "Failed: ${it.message}"), it) }
        }
    }

    private val appSettings: AppSettings by inject(mode = LazyThreadSafetyMode.NONE)

    private var coroutineScope: CoroutineScope? = null
    private var windowManager: WindowManager? = null
    private var feed: UsbGrabberPreviewFeed? = null

    private var windowView: PreviewWindowView? = null
    private var showJob: Job? = null // Settings loading, the window being added
    private var renderJob: Job? = null // The feed's state on the window
    private var feedJob: Job? = null // The handle on the camera, from the first show until the service ends
    private var stopJob: Job? = null // The hand-over after "Full screen"

    // Same reasoning as OverlayService: a failure of this service's own work stops it, it never takes the process down.
    private val serviceCoroutineExceptionHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, cause ->
        XLog.e(getLog("serviceCoroutineExceptionHandler", "Unhandled: ${cause.message}"), cause)
        runCatching { stopSelf() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        XLog.d(getLog("onCreate"))
        // Started with startForegroundService(): foreground first, before anything can stop it.
        if (goForeground().not()) {
            stopSelf()
            return
        }
        runCatching {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + serviceCoroutineExceptionHandler)
            coroutineScope = scope
            windowManager = getSystemService(WindowManager::class.java)
            feed = UsbGrabberPreviewFeed(this)

            // A revoked "display over other apps" hides the window and tells nobody: stop, and let go of the camera.
            scope.launch {
                while (isActive) {
                    delay(PERMISSION_CHECK_INTERVAL)
                    if (Settings.canDrawOverlays(this@PreviewWindowService).not()) {
                        XLog.w(this@PreviewWindowService.getLog("onCreate", "Overlay permission revoked. Stopping."))
                        closeAndStop("PermissionRevoked")
                    }
                }
            }
        }.onFailure { cause ->
            XLog.e(getLog("onCreate", "Start failed: ${cause.message}"), cause)
            stopSelf()
        }
    }

    private fun goForeground(): Boolean = runCatching {
        createNotificationChannel()
        val foregroundServiceType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(), foregroundServiceType)
    }.onFailure { XLog.e(getLog("goForeground", "Failed: ${it.message}"), it) }.isSuccess

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        XLog.d(getLog("onStartCommand", "action: ${intent?.action}"))
        runCatching {
            when (intent?.action) {
                ACTION_SHOW -> show()
                ACTION_CLOSE -> closeAndStop("Notification")
                // Nothing to show: never a window that reappears by itself.
                else -> if (windowView == null && showJob?.isActive != true) stopSelf()
            }
        }.onFailure { cause ->
            XLog.e(getLog("onStartCommand", "Failed: ${cause.message}. Stopping."), cause)
            runCatching { stopSelf() }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The window metrics may follow the configuration a moment later: read once both have settled.
        windowView?.let { view -> view.post { view.onScreenChanged() } }
    }

    override fun onDestroy() {
        XLog.d(getLog("onDestroy"))
        // Ends the feed: its handle is closed (an open still in progress is left), the camera released if nobody
        // else uses it.
        coroutineScope?.cancel()
        coroutineScope = null
        removeWindow()
        windowManager = null
        feed = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    @MainThread
    private fun show() {
        val scope = coroutineScope ?: return stopSelf()
        // Asked again while handing over to the full screen: the window comes back, on the handle it still holds.
        stopJob?.cancel()
        stopJob = null
        if (windowView != null || showJob?.isActive == true) return
        if (isSupported.not() || Settings.canDrawOverlays(this).not()) {
            XLog.w(getLog("show", "No overlay permission. Stopping."))
            stopSelf()
            return
        }

        showJob = scope.launch {
            // The window's remembered place, and the resolution the feed asks for.
            if (appSettings.awaitLoaded(SETTINGS_LOAD_TIMEOUT).not()) XLog.w(this@PreviewWindowService.getLog("show", "Settings not loaded. Defaults."))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return@launch // Unreachable (isSupported), keeps the API check provable.
            if (addWindow().not()) {
                stopSelf()
                return@launch
            }
            // In the service's scope, not this job's: the handle outlives a window taken away for the hand-over.
            if (feedJob == null) {
                val currentFeed = feed ?: return@launch
                feedJob = scope.launch { currentFeed.run { UsbGrabberResolution.parse(appSettings.data.value.usbGrabberResolution) } }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @MainThread
    private fun addWindow(): Boolean {
        val scope = coroutineScope ?: return false
        val wm = windowManager ?: return false
        val currentFeed = feed ?: return false
        val settings = appSettings.data.value
        val view = runCatching {
            PreviewWindowView(
                // The app's theme, for the views' defaults; the service itself has the splash theme.
                context = ContextThemeWrapper(this, R.style.Theme_ScreenStream),
                windowManager = wm,
                savedPlace = UsbGrabberWindowPlacement.savedPlace(settings),
                listener = WindowListener(currentFeed)
            )
        }.onFailure { XLog.e(getLog("addWindow", "Failed: ${it.message}"), it) }.getOrNull() ?: return false

        return runCatching { wm.addView(view, view.windowLayoutParams) }
            .onSuccess {
                windowView = view
                renderJob = scope.launch { currentFeed.state.collect { state -> view.render(state) } }
            }
            .onFailure { XLog.e(getLog("addWindow", "Failed: ${it.message}"), it) }
            .isSuccess
    }

    @MainThread
    private fun removeWindow() {
        renderJob?.cancel()
        renderJob = null
        windowView?.let { view -> runCatching { windowManager?.removeView(view) } }
        windowView = null
    }

    @MainThread
    private fun closeAndStop(reason: String) {
        XLog.d(getLog("closeAndStop", reason))
        removeWindow()
        stopSelf()
    }

    /**
     * "Full screen": the app comes forward with its full-screen preview, and the window goes - at once from the
     * screen, its camera handle [HANDOVER_GRACE] later, once the app's preview has joined the open camera.
     */
    @MainThread
    private fun expand() {
        val intent = SingleActivity.getIntent(applicationContext)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(SingleActivity.EXTRA_OPEN_USB_GRABBER_PREVIEW, true)
        runCatching { startActivity(intent) }
            .onFailure { XLog.w(getLog("expand", "Failed: ${it.message}"), it) }
        showJob?.cancel()
        showJob = null
        removeWindow()
        stopJob?.cancel()
        stopJob = coroutineScope?.launch {
            delay(HANDOVER_GRACE)
            stopSelf()
        }
    }

    // A scope of its own: a close right after the drag must not lose the write.
    private fun savePlace(place: FloatingWindowPlace) {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                appSettings.updateData { UsbGrabberWindowPlacement.withPlace(this, place) }
            }.onFailure { XLog.e(this@PreviewWindowService.getLog("savePlace", "Failed: ${it.message}"), it) }
        }
    }

    private inner class WindowListener(private val feed: UsbGrabberPreviewFeed) : PreviewWindowView.Listener {
        override fun onSurfaceCreated(surface: Surface) = feed.setSurface(surface)
        override fun onSurfaceDestroyed(surface: Surface) = feed.clearSurface(surface)
        override fun onRetry() = feed.retry()
        override fun onFullScreen() = expand()
        override fun onClose() = closeAndStop("CloseButton")
        override fun onPlaced(place: FloatingWindowPlace) = savePlace(place)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel(CHANNEL_WINDOW, getString(R.string.app_usb_grabber_window), NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableLights(false)
                enableVibration(false)
                setShowBadge(false)
            }.let { getSystemService(NotificationManager::class.java).createNotificationChannel(it) }
        }
    }

    private fun createNotification(): Notification {
        val contentPendingIntent =
            PendingIntent.getActivity(this, 5, SingleActivity.getIntent(this), PendingIntent.FLAG_IMMUTABLE)
        val closePendingIntent = PendingIntent.getService(
            this, 6, Intent(this, PreviewWindowService::class.java).setAction(ACTION_CLOSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_WINDOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentTitle(getString(R.string.app_usb_grabber_window_notification_title))
            .setContentText(getString(R.string.app_usb_grabber_window_notification_content))
            .setSmallIcon(R.drawable.ic_notification_small_24dp)
            .setContentIntent(contentPendingIntent)
            .addAction(NotificationCompat.Action(null, getString(R.string.app_usb_grabber_window_close), closePendingIntent))
            .build()
    }
}
