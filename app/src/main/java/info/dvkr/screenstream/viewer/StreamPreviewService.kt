package info.dvkr.screenstream.viewer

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
import info.dvkr.screenstream.ui.preview.fullScreenOpen
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.android.ext.android.inject
import java.lang.ref.WeakReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The grabber's full screen takes over from the stream's: the preview goes on in its floating window where one can show it, and closes
 * where none can, rather than play on with no host.
 */
internal fun StreamPreviewController.leaveFullScreenForAnother(context: Context) =
    leaveFullScreenForAnother(StreamPreviewService.isWindowSupported && Settings.canDrawOverlays(context)) { StreamPreviewService.showWindowOverFullScreen(context) }

/** As above, with [showWindow] false when the window's service could not be asked for: with no host left, the preview closes as unavailable. */
internal fun StreamPreviewController.leaveFullScreenForAnother(windowPossible: Boolean, showWindow: () -> Boolean) {
    if (StreamPreviewWindowRules.keepsPlayingAfterFullScreen(ui.value, windowPossible).not()) return close()
    if (showWindow().not()) closeUnavailable()
    leaveFullScreen()
}

/**
 * "Window" on the full screen: the full screen leaves once [showWindow] has asked for the window. False when it could not: the full screen
 * stays to show the preview closing as unavailable.
 */
internal fun StreamPreviewController.moveToWindow(showWindow: () -> Boolean): Boolean {
    if (showWindow().not()) {
        closeUnavailable()
        return false
    }
    leaveFullScreen()
    return true
}

/**
 * True once the full screen has attached a surface of its own: one not attached [before] and not [window]'s; false after [timeout]. A
 * surface the player could not draw to counts, since the full screen shows then.
 */
internal suspend fun StreamPreviewController.awaitFullScreenSurface(before: Set<Surface>, window: () -> Surface?, timeout: Duration): Boolean =
    withTimeoutOrNull(timeout) {
        combine(attachedSurfaces, failedSurfaces) { attached, failed -> attached + failed }
            .first { surfaces -> StreamPreviewWindowRules.fullScreenAttached(before, surfaces, window()) }
    } != null

/**
 * Keeps the stream preview playing while the user is in another app: a foreground service of type mediaPlayback, notification 402
 * "Preview: <name>" with Close. It holds nothing of the preview: [StreamPreviewController] owns the player. Started by the controller's
 * open, from the app in the foreground; it ends itself once the controller has no preview, and an end for any other reason closes the
 * preview. It never restarts and touches no other service of the app.
 *
 * It also hosts the preview's floating window ([StreamPreviewWindowView], Android 8 and later, with the "display over other apps"
 * permission), opened from the full screen. The window only shows a surface of its own to the player, so moving between it and the full
 * screen keeps the playback. It goes when the preview closes (after its close message), when the full screen takes over, and when the
 * permission is revoked, which closes the preview too.
 *
 * It stops only itself, and only after `startForeground` ([StreamPreviewServiceStop]): a service started with `startForegroundService`
 * and stopped before that call takes the process down, the app's own stream with it.
 *
 * Main thread only.
 */
public class StreamPreviewService : Service() {

    internal companion object {
        private const val NOTIFICATION_ID = 402
        private const val CHANNEL_PREVIEW = "info.dvkr.screenstream.NOTIFICATION_CHANNEL_STREAM_PREVIEW"
        private const val ACTION_START = "info.dvkr.screenstream.viewer.ACTION_START_STREAM_PREVIEW"
        private const val ACTION_CLOSE = "info.dvkr.screenstream.viewer.ACTION_CLOSE_STREAM_PREVIEW"
        private const val ACTION_SHOW_WINDOW = "info.dvkr.screenstream.viewer.ACTION_SHOW_STREAM_PREVIEW_WINDOW"
        private const val EXTRA_OVER_FULL_SCREEN = "info.dvkr.screenstream.viewer.EXTRA_OVER_FULL_SCREEN"

        // PendingIntent request codes no other notification of the app uses: extras do not tell two PendingIntents apart.
        private const val REQUEST_OPEN = 12
        private const val REQUEST_CLOSE = 13

        // Generous: the app normally has them loaded already, and without them the window opens in its first-open corner.
        private val SETTINGS_LOAD_TIMEOUT = 5.seconds

        // A revoked "display over other apps" broadcasts nothing; the window is gone from the screen then anyway.
        private val PERMISSION_CHECK_INTERVAL = 2.seconds

        // "Full screen" in the window: how long the window waits for the full screen's surface before it stays.
        private val FULL_SCREEN_WAIT = 3.seconds

        // The host's stop reaches the running service here, and the service stops itself.
        private var running: WeakReference<StreamPreviewService>? = null

        /** TYPE_APPLICATION_OVERLAY. */
        internal val isWindowSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

        /** From the app in the foreground: the tap that opened a preview. */
        internal fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, StreamPreviewService::class.java).setAction(ACTION_START)) }
                .onFailure { XLog.w(getLog("start", "Failed: ${it.javaClass.simpleName}"), it) }
        }

        /**
         * From the full screen in the foreground, with the overlay permission held: the open preview moves into the floating window. False
         * when the service could not be started.
         */
        internal fun showWindow(context: Context): Boolean =
            runCatching { ContextCompat.startForegroundService(context, Intent(context, StreamPreviewService::class.java).setAction(ACTION_SHOW_WINDOW)) }
                .onFailure { XLog.w(getLog("showWindow", "Failed: ${it.javaClass.simpleName}"), it) }
                .isSuccess

        /** As [showWindow], from a full screen another one replaces: a window never placed opens clear of that one's controls. */
        internal fun showWindowOverFullScreen(context: Context): Boolean =
            runCatching {
                val intent = Intent(context, StreamPreviewService::class.java).setAction(ACTION_SHOW_WINDOW).putExtra(EXTRA_OVER_FULL_SCREEN, true)
                ContextCompat.startForegroundService(context, intent)
            }
                .onFailure { XLog.w(getLog("showWindowOverFullScreen", "Failed: ${it.javaClass.simpleName}"), it) }
                .isSuccess
    }

    /** The controller's host. Main thread. */
    internal class Host(private val context: Context) : PreviewHost {
        override fun start() = StreamPreviewService.start(context)

        // A service not yet foreground ends itself in onStartCommand when it finds no preview.
        override fun stop() {
            running?.get()?.stopIfEnded("Host")
        }
    }

    private val controller: StreamPreviewController by inject(mode = LazyThreadSafetyMode.NONE)
    private val appSettings: AppSettings by inject(mode = LazyThreadSafetyMode.NONE)

    private var coroutineScope: CoroutineScope? = null
    private val stop = StreamPreviewServiceStop()
    private var shownName: String? = null

    private val windowCorner = StreamPreviewWindowCorner()

    private var windowManager: WindowManager? = null
    private var windowView: StreamPreviewWindowView? = null
    private var windowListener: WindowListener? = null
    private var showJob: Job? = null // Settings loading, the window being added
    private var windowJob: Job? = null // The window following the preview, and the permission check
    private var expanding: Job? = null // "Full screen" asked for: the window stays until the full screen has a surface

    // A failure of this service's own work stops it and the preview, never the process.
    private val serviceCoroutineExceptionHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, cause ->
        XLog.e(getLog("serviceCoroutineExceptionHandler", "Unhandled: ${cause.javaClass.simpleName}"), cause)
        runCatching { controller.close() }
        runCatching { stopSelf() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        XLog.d(getLog("onCreate"))
        running = WeakReference(this)
        // Started with startForegroundService(): foreground first, before anything can stop it.
        if (goForeground().not()) {
            controller.close()
            stopSelf()
            return
        }
        runCatching {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + serviceCoroutineExceptionHandler)
            coroutineScope = scope
            scope.launch {
                controller.ui.collect { ui ->
                    if (ui == null || ui.phase is PreviewPhase.Closed) stopIfEnded("Ended")
                    else if (ui.name != shownName) updateNotification(ui.name)
                }
            }
            // A window opened over a full screen would lie over the app's bottom tabs once none is open.
            scope.launch {
                fullScreenOpen.collect { open -> if (windowCorner.fullScreenOpen(open)) windowView?.setInitialCorner(windowCorner.corner) }
            }
        }.onFailure { cause ->
            XLog.e(getLog("onCreate", "Start failed: ${cause.javaClass.simpleName}"), cause)
            controller.close()
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        XLog.d(getLog("onStartCommand", "action: ${intent?.action}"))
        stop.started(startId)
        runCatching {
            if (intent?.action == ACTION_CLOSE) controller.close()
            if (intent?.action == ACTION_SHOW_WINDOW) {
                windowCorner.windowAsked(intent.getBooleanExtra(EXTRA_OVER_FULL_SCREEN, false))
                showWindow()
            }
            // Also a start that arrives after its preview has gone.
            stopIfEnded("Start")
        }.onFailure { cause ->
            XLog.e(getLog("onStartCommand", "Failed: ${cause.javaClass.simpleName}. Stopping."), cause)
            runCatching { controller.close() }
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
        XLog.d(getLog("onDestroy", "ending=${stop.ending}"))
        coroutineScope?.cancel()
        coroutineScope = null
        removeWindow()
        if (running?.get() === this) running = null
        if (stop.closesPreviewOnDestroy) controller.close()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    /**
     * Stops the service once the controller has no preview, or only its close message with no window to show it; a start sent since keeps
     * it ([stopSelfResult] of the last start).
     */
    @MainThread
    private fun stopIfEnded(reason: String) {
        val ended = { StreamPreviewWindowRules.serviceEnds(controller.ui.value, windowShown = windowView != null) }
        stop.stopIfEnded(ended) { startId -> stopSelfResult(startId).also { XLog.d(getLog("stopIfEnded", "$reason: stopping=$it")) } }
    }

    @MainThread
    private fun showWindow() {
        val scope = coroutineScope ?: return
        if (windowView != null || showJob?.isActive == true) return
        if (isWindowSupported.not() || Settings.canDrawOverlays(this).not()) {
            XLog.w(getLog("showWindow", "No overlay permission"))
            // The full screen has gone: without a window nothing would show the preview.
            if (controller.fullScreen.value.not()) controller.close()
            return
        }
        showJob = scope.launch {
            // The window's remembered place.
            if (appSettings.awaitLoaded(SETTINGS_LOAD_TIMEOUT).not()) XLog.w(this@StreamPreviewService.getLog("showWindow", "Settings not loaded. Defaults."))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return@launch // Unreachable (isWindowSupported), keeps the API check provable.
            // The preview may have closed, or gone back to the full screen, while the settings loaded.
            if (StreamPreviewWindowRules.opens(controller.ui.value, controller.fullScreen.value)) addWindow()
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @MainThread
    private fun addWindow() {
        val scope = coroutineScope ?: return
        // The full screen has gone already: a window that cannot be added leaves the preview without a host, so it closes.
        val wm = runCatching { getSystemService(WindowManager::class.java) }.getOrNull() ?: return controller.closeUnavailable()
        val settings = appSettings.data.value
        val listener = WindowListener()
        val view = runCatching {
            StreamPreviewWindowView(
                // The app's theme, for the views' defaults; the service itself has the splash theme.
                context = ContextThemeWrapper(this, R.style.Theme_ScreenStream),
                windowManager = wm,
                savedPlace = StreamPreviewWindowPlacement.savedPlace(settings),
                initialCorner = windowCorner.corner,
                listener = listener
            )
        }.onFailure { XLog.e(getLog("addWindow", "Failed: ${it.javaClass.simpleName}"), it) }.getOrNull() ?: return controller.closeUnavailable()
        // The picture's shape before addView copies the layout: until the window is laid out, a change of it does not reach the screen.
        val ui = controller.ui.value ?: return
        view.render(PreviewLook.of(ui), ui.videoWidth, ui.videoHeight, surfaceFailed = false, drawn = false)
        runCatching { wm.addView(view, view.windowLayoutParams) }
            .onFailure { XLog.e(getLog("addWindow", "Failed: ${it.javaClass.simpleName}"), it) }
            .getOrNull() ?: return controller.closeUnavailable()

        windowManager = wm
        windowView = view
        windowListener = listener
        windowJob = scope.launch {
            launch {
                combine(controller.ui, controller.fullScreen, controller.failedSurfaces, controller.drawnSurfaces) { ui, fullScreen, failed, drawn ->
                    WindowInput(ui, fullScreen, failed, drawn)
                }.collect { (ui, fullScreen, failed, drawn) ->
                    if (ui != null && StreamPreviewWindowRules.stays(ui, fullScreen, expanding = expanding?.isActive == true)) {
                        val surface = listener.surface
                        view.render(
                            PreviewLook.of(ui), ui.videoWidth, ui.videoHeight,
                            surfaceFailed = surface?.let { it in failed } == true,
                            drawn = surface?.let { it in drawn } == true
                        )
                    } else {
                        removeWindow()
                        stopIfEnded("WindowGone")
                    }
                }
            }
            // A revoked "display over other apps" hides the window and tells nobody: the preview closes with it.
            launch {
                while (isActive) {
                    delay(PERMISSION_CHECK_INTERVAL)
                    if (Settings.canDrawOverlays(this@StreamPreviewService).not()) {
                        XLog.w(this@StreamPreviewService.getLog("addWindow", "Overlay permission revoked. Closing the preview."))
                        removeWindow()
                        controller.close()
                    }
                }
            }
        }
    }

    @MainThread
    private fun removeWindow() {
        showJob?.cancel()
        showJob = null
        windowJob?.cancel()
        windowJob = null
        expanding?.cancel()
        expanding = null
        windowListener = null
        windowView?.let { view -> runCatching { windowManager?.removeView(view) }.onFailure { XLog.w(getLog("removeWindow", "Failed: ${it.javaClass.simpleName}"), it) } }
        windowView = null
    }

    /**
     * "Full screen": the app comes forward with the preview on full screen, and the window goes once the full screen has a surface of its
     * own; the player plays on. A background start the system blocks does not throw: then no surface comes, and the window stays.
     */
    @MainThread
    private fun expand() {
        if (expanding?.isActive == true) return
        val scope = coroutineScope ?: return
        val intent = SingleActivity.getIntent(applicationContext)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(SingleActivity.EXTRA_OPEN_STREAM_PREVIEW, true)
        val started = runCatching { startActivity(intent) }
            .onFailure { XLog.w(getLog("expand", "Failed: ${it.javaClass.simpleName}"), it) }
            .isSuccess
        // The window shows the message for its time.
        if (started.not()) return controller.closeUnavailable()
        val before = controller.attachedSurfaces.value
        // Dispatched: the full screen attaches its surface from a surface callback, which this must not run inside.
        expanding = scope.launch(Dispatchers.Main) {
            if (controller.awaitFullScreenSurface(before, { windowListener?.surface }, FULL_SCREEN_WAIT)) {
                removeWindow()
                // A close message the window showed goes on in the app.
                stopIfEnded("FullScreen")
            } else {
                XLog.w(this@StreamPreviewService.getLog("expand", "No full screen within $FULL_SCREEN_WAIT. The window stays."))
                controller.leaveFullScreen()
            }
        }
        // Also when the activity comes back from its saved state, where it leaves the extra alone.
        controller.showFullScreen()
    }

    @MainThread
    private fun toggleSound() {
        val ui = controller.ui.value ?: return
        when (PreviewLook.of(ui).sound) {
            SoundButton.MUTED -> controller.setAudioEnabled(true)
            SoundButton.ON -> controller.setAudioEnabled(false)
            SoundButton.UNAVAILABLE, SoundButton.ABSENT -> Unit
        }
    }

    // A scope of its own: a close right after the drag must not lose the write.
    private fun savePlace(place: FloatingWindowPlace) {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                appSettings.updateData { StreamPreviewWindowPlacement.withPlace(this, place) }
            }.onFailure { XLog.e(this@StreamPreviewService.getLog("savePlace", "Failed: ${it.javaClass.simpleName}"), it) }
        }
    }

    private data class WindowInput(val ui: PreviewUi?, val fullScreen: Boolean, val failed: Set<Surface>, val drawn: Set<Surface>)

    /** One per window: its surface goes to the controller and back. Called from input and surface callbacks, so nothing here throws. */
    private inner class WindowListener : StreamPreviewWindowView.Listener {
        var surface: Surface? = null
            private set

        override fun onSurfaceCreated(surface: Surface) = guarded("onSurfaceCreated") {
            this.surface = surface
            controller.attachSurface(surface)
        }

        override fun onSurfaceDestroyed(surface: Surface) = guarded("onSurfaceDestroyed") {
            controller.detachSurface(surface)
            if (this.surface === surface) this.surface = null
        }

        override fun onSound() = guarded("onSound") { toggleSound() }
        override fun onFullScreen() = guarded("onFullScreen") { expand() }

        override fun onClose() = guarded("onClose") {
            controller.close()
            removeWindow()
        }

        override fun onPlaced(place: FloatingWindowPlace) = guarded("onPlaced") { savePlace(place) }
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (cause: Exception) {
            XLog.e(getLog(what, "Failed: ${cause.javaClass.simpleName}"), cause)
        }
    }

    private fun goForeground(): Boolean = runCatching {
        createNotificationChannel()
        val foregroundServiceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        val name = controller.ui.value?.name.orEmpty()
        ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(name), foregroundServiceType)
        shownName = name
        stop.wentForeground()
    }.onFailure { XLog.e(getLog("goForeground", "Failed: ${it.javaClass.simpleName}"), it) }.isSuccess

    @MainThread
    private fun updateNotification(name: String) {
        shownName = name
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification(name)) }
            .onFailure { XLog.w(getLog("updateNotification", "Failed: ${it.javaClass.simpleName}"), it) }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel(CHANNEL_PREVIEW, getString(R.string.app_preview_notification_channel), NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableLights(false)
                enableVibration(false)
                setShowBadge(false)
            }.let { getSystemService(NotificationManager::class.java).createNotificationChannel(it) }
        }
    }

    private fun createNotification(name: String): Notification {
        val openIntent = SingleActivity.getIntent(this).putExtra(SingleActivity.EXTRA_OPEN_STREAM_PREVIEW, true)
        val openPendingIntent =
            PendingIntent.getActivity(this, REQUEST_OPEN, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val closePendingIntent = PendingIntent.getService(
            this, REQUEST_CLOSE, Intent(this, StreamPreviewService::class.java).setAction(ACTION_CLOSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_PREVIEW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentTitle(getString(R.string.app_preview_notification_title, name))
            .setSmallIcon(R.drawable.ic_notification_small_24dp)
            .setContentIntent(openPendingIntent)
            .addAction(NotificationCompat.Action(null, getString(R.string.app_preview_close), closePendingIntent))
            .build()
    }
}
