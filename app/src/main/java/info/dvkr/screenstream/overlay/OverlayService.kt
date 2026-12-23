package info.dvkr.screenstream.overlay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.View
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
import info.dvkr.screenstream.common.module.StreamingModule
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.awaitLoaded
import info.dvkr.screenstream.common.ui.OverlayBubbleState
import info.dvkr.screenstream.localrecording.RecordBubbleLook
import info.dvkr.screenstream.localrecording.RecordBubbleSound
import info.dvkr.screenstream.localrecording.RecordBubbleTap
import info.dvkr.screenstream.localrecording.keepStartBlocker
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingState
import info.dvkr.screenstream.remote.ServerRecordingController
import info.dvkr.screenstream.remote.ServerRecordingState
import info.dvkr.screenstream.remote.recordsStream
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.android.ext.android.inject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

public class OverlayService : Service() {

    internal companion object {
        private const val NOTIFICATION_ID = 400
        private const val CHANNEL_OVERLAY = "info.dvkr.screenstream.NOTIFICATION_CHANNEL_OVERLAY"
        private const val ACTION_HIDE = "info.dvkr.screenstream.overlay.ACTION_HIDE"

        internal val isSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

        // How long to wait for DataStore to hand over the REAL settings before giving up. Until then
        // AppSettings/PairingSettings publish their defaults ("button off", "not paired"), and this
        // service may be the very first component of a boot-started process, so it must not read them.
        // Generous on purpose: a wrong read here either hides the user's bubble or rewrites a setting.
        private val SETTINGS_LOAD_TIMEOUT = 10.seconds

        // A window attach can fail for reasons that have nothing to do with what the user wants: a
        // BadTokenException while the system is still settling right after boot, an overlay token that is
        // momentarily gone. Such a failure must NOT cost the user the setting, so it only stops the
        // service. This is the bounded safety valve against an endless "start, fail, get started again"
        // loop: after this many CONSECUTIVE failures in one process the service asks
        // disableIfOverlayPermissionStillMissing() to decide, and that persists `false` only when the
        // overlay permission really is gone. Process-wide (not per instance) because every attempt is a
        // fresh service instance; reset by the first successful attach.
        private const val MAX_ATTACH_FAILURES: Int = 3
        private val attachFailures: AtomicInteger = AtomicInteger(0)

        internal fun getIntent(context: Context): Intent = Intent(context, OverlayService::class.java)

        private fun getHideIntent(context: Context): Intent = getIntent(context).setAction(ACTION_HIDE)
    }

    private val appSettings: AppSettings by inject(mode = LazyThreadSafetyMode.NONE)
    private val pairingSettings: PairingSettings by inject(mode = LazyThreadSafetyMode.NONE)
    private val streamingModulesManager: StreamingModuleManager by inject(mode = LazyThreadSafetyMode.NONE)
    private val recordingController: RecordingController by inject(mode = LazyThreadSafetyMode.NONE)
    private val serverRecordingController: ServerRecordingController by inject(mode = LazyThreadSafetyMode.NONE)
    private val overlayAutoStart: OverlayAutoStart by inject(mode = LazyThreadSafetyMode.NONE)

    private var coroutineScope: CoroutineScope? = null
    private var windowManager: WindowManager? = null
    private var overlayView: OverlayView? = null
    private var micOverlayView: OverlayView? = null
    private var recOverlayView: OverlayView? = null
    private var dismissTargetView: DismissTargetView? = null
    private var currentStreaming: Boolean = false
    private var currentActiveConsumer: Boolean = false
    private var currentMicState: StreamingModule.MicState = StreamingModule.MicState.UNAVAILABLE
    private var micButtonEnabled: Boolean = true
    private var currentRecordingState: RecordingState = RecordingState.Idle()
    private var currentModuleSupportsRecording: Boolean = false
    private var recButtonEnabled: Boolean = true
    private var currentServerRecording: ServerRecordingState = ServerRecordingState()

    private fun micShouldShow(): Boolean =
        micButtonEnabled && currentMicState != StreamingModule.MicState.UNAVAILABLE

    private fun recShouldShow(): Boolean =
        recButtonEnabled && recordingController.isSupported && currentModuleSupportsRecording

    /**
     * The bubble's look for the state last seen, for BOTH painters: the collector, and the moment a
     * window is created. Creation has to read the same fields, because the collector de-duplicates -
     * a window born mid-reconnect gets no further emission and keeps whatever colour it was given.
     */
    private fun bubbleFillColor(): Int = when (OverlayBubbleState.of(currentStreaming, currentActiveConsumer)) {
        OverlayBubbleState.IDLE -> OverlayView.COLOR_IDLE
        // Amber: the capture session (and the Stop action) is alive, the transport is not - the
        // first connect and every reconnect attempt.
        OverlayBubbleState.CONNECTING -> OverlayView.COLOR_CONNECTING
        OverlayBubbleState.ACTIVE -> OverlayView.COLOR_ACTIVE
    }

    /** The stream button's dot (server recording), read by the same painters as [bubbleFillColor]. */
    private fun streamDotVisible(): Boolean = currentServerRecording.recordsStream(currentStreaming)

    private fun micFillColor(): Int =
        if (currentMicState == StreamingModule.MicState.ON) OverlayView.COLOR_ACTIVE else OverlayView.COLOR_IDLE

    private fun micIconRes(): Int =
        if (currentMicState == StreamingModule.MicState.ON) R.drawable.mic_24px else R.drawable.mic_off_24px

    @RequiresApi(Build.VERSION_CODES.O)
    private fun recFillColor(): Int = when (RecordBubbleLook.of(currentRecordingState)) {
        RecordBubbleLook.IDLE -> OverlayView.COLOR_IDLE
        RecordBubbleLook.RECORDING -> OverlayView.COLOR_RECORDING
        RecordBubbleLook.ERROR -> OverlayView.COLOR_WARNING
    }

    private fun updateRecOverlayView() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        recOverlayView?.let { view ->
            view.visibility = if (recShouldShow()) View.VISIBLE else View.GONE
            view.setAppearance(fillColor = recFillColor(), iconRes = R.drawable.radio_button_checked_24px)
            val silent = RecordBubbleSound.silent(currentRecordingState)
            view.setNoSoundMark(silent, getString(if (silent) R.string.app_overlay_rec_button_no_sound else R.string.app_overlay_rec_button))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * A coroutine of this service must never take the PROCESS with it. On a boot start there is no
     * Activity, no user watching and no receiver on the stack, and the default handler would turn any
     * failure - a Koin lookup, a DataStore read - into a crash the user blames on the reboot. Logs, stops
     * the service, and writes NOTHING: a failure says nothing about what the user wants, so the next boot,
     * app launch or MY_PACKAGE_REPLACED brings the bubble back.
     */
    private val serviceCoroutineExceptionHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, cause ->
        XLog.e(getLog("serviceCoroutineExceptionHandler", "Unhandled: ${cause.message}"), cause)
        runCatching { stopSelf() }
            .onFailure { XLog.e(getLog("serviceCoroutineExceptionHandler", "stopSelf failed: ${it.message}"), it) }
    }

    override fun onCreate() {
        super.onCreate()
        XLog.d(getLog("onCreate"))

        // BOOT-CRITICAL PATH. This service can be the FIRST component of the process: BootCompletedReceiver
        // starts it with no Activity ever created, and the receiver's runCatching covers NONE of what
        // follows - startForegroundService() only queues the start and returns, so everything below runs
        // later, on the main thread, with no receiver on the stack. An escaping throw would crash the
        // process during boot, which reads to the user as "the phone broke after restarting". So every step
        // that can fail is caught HERE and stops the SERVICE instead: going foreground, the Koin lookups
        // behind the injected fields, and - through the scope's handler - the settings reads.
        if (goForeground().not()) {
            XLog.e(getLog("onCreate", "Could not go foreground. Stopping, settings untouched."))
            stopSelf()
            return
        }

        runCatching { startOverlayWork() }.onFailure { cause ->
            XLog.e(getLog("onCreate", "Start failed: ${cause.message}. Stopping, settings untouched."), cause)
            stopSelf()
        }
    }

    /**
     * Creates the notification channel and goes foreground. `false` means the caller MUST stopSelf() at
     * once: a service started with startForegroundService() that neither goes foreground nor stops is
     * killed by the platform (ForegroundServiceDidNotStartInTimeException).
     *
     * The channel is created here rather than by the UI, which on a boot start never runs, and
     * startForeground needs no POST_NOTIFICATIONS - without that grant on API 33+ the service still
     * starts, only its silent IMPORTANCE_MIN notification stays hidden.
     */
    private fun goForeground(): Boolean = runCatching {
        createNotificationChannel()
        val foregroundServiceType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else 0 // ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE (API 29 constant), raw value for API < 29
        ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(), foregroundServiceType)
    }.onFailure { XLog.e(getLog("goForeground", "Failed: ${it.message}"), it) }.isSuccess

    /** Everything after going foreground. Runs inside [onCreate]'s runCatching - see the note there. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startOverlayWork() {
        if (isSupported.not()) {
            // Nothing about the user's setting is wrong here, so it is NOT turned off.
            XLog.w(getLog("startOverlayWork", "Overlay not supported below API 26. Stopping."))
            stopSelf()
            return
        }

        if (Settings.canDrawOverlays(this).not()) {
            XLog.w(getLog("startOverlayWork", "No overlay permission. Stopping."))
            disableIfOverlayPermissionStillMissing()
            stopSelf()
            return
        }

        // Forces the Koin lookups NOW, while onCreate's runCatching still covers them: a container
        // that is missing or broken must stop the service, not crash the process from inside a collector.
        val modulesManager = streamingModulesManager
        val settings = appSettings
        val pairing = pairingSettings
        val recording = recordingController
        val serverRecording = serverRecordingController

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + serviceCoroutineExceptionHandler)
            .also { coroutineScope = it }

        // The two stream-state collectors below read no settings, so they attach right away; both are
        // null-safe against the overlay views not existing yet (they are added once the settings load).
        modulesManager.activeModuleStateFlow
            .flatMapLatest { module ->
                if (module == null) flowOf(false to false)
                else combine(module.isStreaming, module.hasActiveConsumer) { streaming, activeConsumer ->
                    streaming to activeConsumer
                }
            }
            .distinctUntilChanged()
            .onEach { (streaming, activeConsumer) ->
                currentStreaming = streaming
                currentActiveConsumer = activeConsumer
                if (Settings.canDrawOverlays(this).not()) {
                    XLog.w(getLog("isStreaming", "Overlay permission revoked. Stopping."))
                    stopSelf()
                } else {
                    // Green only while media actually flows (RTSP ACTIVE / WebRTC LIVE); see
                    // bubbleFillColor. Reads only StreamingModule, so it stays generic for both modules.
                    overlayView?.setAppearance(fillColor = bubbleFillColor(), iconRes = R.drawable.stream_24px)
                    overlayView?.setDotVisible(streamDotVisible())
                }
            }
            .catch { XLog.e(getLog("isStreaming.catch: ${it.message}"), it) }
            .launchIn(scope)

        serverRecording.state
            .onEach { state ->
                currentServerRecording = state
                overlayView?.setDotVisible(streamDotVisible())
            }
            .catch { XLog.e(getLog("serverRecording.catch: ${it.message}"), it) }
            .launchIn(scope)

        modulesManager.activeModuleStateFlow
            .flatMapLatest { module -> module?.micStateFlow ?: flowOf(StreamingModule.MicState.UNAVAILABLE) }
            .distinctUntilChanged()
            .onEach { micState ->
                currentMicState = micState
                micOverlayView?.let { view ->
                    view.visibility = if (micShouldShow()) View.VISIBLE else View.GONE
                    view.setAppearance(fillColor = micFillColor(), iconRes = micIconRes())
                }
            }
            .catch { XLog.e(getLog("micState.catch: ${it.message}"), it) }
            .launchIn(scope)

        // supportsRecording is a plain property: re-read for every module that becomes active.
        modulesManager.activeModuleStateFlow
            .map { module -> module?.supportsRecording == true }
            .distinctUntilChanged()
            .onEach { supported ->
                currentModuleSupportsRecording = supported
                updateRecOverlayView()
            }
            .catch { XLog.e(getLog("supportsRecording.catch: ${it.message}"), it) }
            .launchIn(scope)

        recording.state
            .onEach { state ->
                currentRecordingState = state
                updateRecOverlayView()
            }
            .catch { XLog.e(getLog("recordingState.catch: ${it.message}"), it) }
            .launchIn(scope)

        // Everything that READS a setting waits for DataStore first. On a boot start this coroutine is
        // what actually puts the bubble on screen, and the wait also protects the remembered bubble
        // position: reading it too early would silently move the bubble back to its default corner.
        scope.launch {
            if (settings.awaitLoaded(SETTINGS_LOAD_TIMEOUT).not()) {
                XLog.w(getLog("startOverlayWork", "Settings not loaded in $SETTINGS_LOAD_TIMEOUT. Stopping, settings untouched."))
                stopSelf()
                return@launch
            }

            if (settings.data.value.anyFloatingButtonEnabled.not()) {
                XLog.d(getLog("startOverlayWork", "Both floating buttons are off. Stopping."))
                stopSelf()
                return@launch
            }

            // Unreachable (isSupported was checked above), but it keeps the API-26 requirement of the
            // overlay window type provable at this call site.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return@launch

            // The stream button (with its mic button) and the record button have a switch each. One collector
            // for all three, so a window is added or removed, and the service stopped, from one consistent read.
            settings.data
                .map { Triple(it.floatingButtonEnabled, it.floatingMicButtonEnabled, it.floatingRecButtonEnabled) }
                .distinctUntilChanged()
                .onEach { (streamEnabled, micEnabled, recEnabled) -> applyButtonSettings(streamEnabled, micEnabled, recEnabled) }
                .catch { XLog.e(getLog("buttonSettings.catch: ${it.message}"), it) }
                .launchIn(scope)
        }

        scope.launch {
            // Same "defaults first" hazard on the pairing store: its default token is blank, which reads
            // as "not paired". Waiting for the real value replaces the old 5 s guess, which killed the
            // bubble outright whenever DataStore took longer than that (likely during boot).
            if (pairing.awaitLoaded(SETTINGS_LOAD_TIMEOUT).not()) {
                XLog.w(getLog("pairingSettings", "Pairing not loaded in $SETTINGS_LOAD_TIMEOUT. Stopping, settings untouched."))
                stopSelf()
                return@launch
            }

            var everPaired = false
            pairing.data.map { it.deviceToken.isNotBlank() }.distinctUntilChanged().collect { paired ->
                when {
                    paired -> everPaired = true

                    // Paired -> unpaired while running: the button cannot work any more, so the setting
                    // follows reality and the switch in Settings shows it as off.
                    everPaired -> {
                        XLog.d(getLog("pairingSettings", "Unpaired. Stopping."))
                        disableAndStop()
                    }

                    // Started while genuinely unpaired (a loaded read, not a default): just stop. The
                    // user's floating-button choice is none of our business here.
                    else -> {
                        XLog.d(getLog("pairingSettings", "Not paired. Stopping."))
                        stopSelf()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        XLog.d(getLog("onStartCommand", "action: ${intent?.action}"))

        // Same reasoning as onCreate: this runs on the main thread of a possibly boot-started process, so
        // a throw here would be a crash at boot. Stop the service instead, without writing anything.
        return runCatching { handleStartCommand(intent) }
            .onFailure { cause ->
                XLog.e(getLog("onStartCommand", "Failed: ${cause.message}. Stopping, settings untouched."), cause)
                runCatching { stopSelf() }
            }
            .getOrDefault(START_NOT_STICKY)
    }

    private fun handleStartCommand(intent: Intent?): Int {
        if (intent?.action == ACTION_HIDE) {
            disableAndStop()
            return START_NOT_STICKY
        }

        if (isSupported.not()) {
            XLog.w(getLog("onStartCommand", "Overlay not supported below API 26. Stopping."))
            stopSelf()
            return START_NOT_STICKY
        }

        if (Settings.canDrawOverlays(this).not()) {
            XLog.w(getLog("onStartCommand", "No overlay permission. Stopping."))
            disableIfOverlayPermissionStillMissing()
            stopSelf()
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    override fun onDestroy() {
        XLog.d(getLog("onDestroy"))
        coroutineScope?.cancel()
        coroutineScope = null
        detachOverlayViews()
        windowManager = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun requireWindowManager(): WindowManager =
        windowManager ?: getSystemService(WindowManager::class.java).also { windowManager = it }

    /**
     * Brings the windows in line with the three switches: the stream button and its mic button exist while
     * [streamEnabled], the record button while [recEnabled], and with both off the service stops. A switch
     * turned off here was turned off by the user (Settings, or a bubble dragged to close), so nothing is written.
     */
    @MainThread
    @RequiresApi(Build.VERSION_CODES.O)
    private fun applyButtonSettings(streamEnabled: Boolean, micEnabled: Boolean, recEnabled: Boolean) {
        if (streamEnabled.not() && recEnabled.not()) {
            XLog.d(getLog("applyButtonSettings", "Both floating buttons are off. Stopping."))
            stopSelf()
            return
        }

        micButtonEnabled = micEnabled
        recButtonEnabled = recEnabled
        try {
            if (streamEnabled) addStreamViews() else removeStreamViews()
            if (recEnabled) addRecView() else removeRecView()
            micOverlayView?.visibility = if (micShouldShow()) View.VISIBLE else View.GONE
            updateRecOverlayView()
            // Attached and visible: the process is healthy, so the failure budget starts over.
            attachFailures.set(0)
        } catch (cause: Throwable) {
            XLog.e(getLog("applyButtonSettings", cause.message), cause)
            detachOverlayViews() // Whatever did attach before the failure must not be left behind.
            onAttachFailed()
            return
        }
        updateNotification(streamEnabled, recEnabled)
    }

    /** The stream button and, under it, the mic button. Throws what WindowManager.addView throws. */
    @MainThread
    @RequiresApi(Build.VERSION_CODES.O)
    private fun addStreamViews() {
        if (overlayView != null) return
        val settingsData = appSettings.data.value
        val windowManager = requireWindowManager()
        val view = OverlayView(
            context = this,
            windowManager = windowManager,
            initialX = if (settingsData.floatingButtonX >= 0) settingsData.floatingButtonX else OverlayView.defaultX(this),
            initialY = if (settingsData.floatingButtonY >= 0) settingsData.floatingButtonY else OverlayView.defaultY(this),
            iconRes = R.drawable.stream_24px,
            contentDescription = getString(R.string.app_pref_floating_button),
            onTap = ::onBubbleTap,
            onDragStart = ::showDismissTarget,
            onDragMove = ::onBubbleDragMove,
            onDragEnd = { x, y, cx, cy ->
                if (releasedOverDismiss(cx, cy)) {
                    XLog.d(getLog("onDragEnd", "Stream button dragged to dismiss"))
                    // Gone at once; the settings collector then removes the windows, or stops the service
                    // when the record button is off too. The write must outlive that stop.
                    overlayView?.visibility = View.GONE
                    micOverlayView?.visibility = View.GONE
                    launchDetachedIo("dismissStreamButton") { appSettings.updateData { copy(floatingButtonEnabled = false) } }
                } else {
                    coroutineScope?.launch(Dispatchers.IO) { appSettings.updateData { copy(floatingButtonX = x, floatingButtonY = y) } }
                }
            }
        )

        val micView = OverlayView(
            context = this,
            windowManager = windowManager,
            initialX = if (settingsData.floatingMicButtonX >= 0) settingsData.floatingMicButtonX else OverlayView.defaultX(this),
            initialY = if (settingsData.floatingMicButtonY >= 0) settingsData.floatingMicButtonY else OverlayView.defaultMicY(this),
            iconRes = R.drawable.mic_off_24px,
            contentDescription = getString(R.string.app_overlay_mic_button),
            onTap = ::onMicBubbleTap,
            onDragStart = ::showDismissTarget,
            onDragMove = ::onBubbleDragMove,
            onDragEnd = { x, y, cx, cy ->
                if (releasedOverDismiss(cx, cy)) {
                    XLog.d(getLog("onDragEnd", "Mic button dragged to dismiss"))
                    micButtonEnabled = false
                    micOverlayView?.visibility = View.GONE
                    coroutineScope?.launch(Dispatchers.IO) { appSettings.updateData { copy(floatingMicButtonEnabled = false) } }
                } else {
                    coroutineScope?.launch(Dispatchers.IO) { appSettings.updateData { copy(floatingMicButtonX = x, floatingMicButtonY = y) } }
                }
            }
        )

        windowManager.addView(view, view.windowLayoutParams)
        overlayView = view
        view.setAppearance(fillColor = bubbleFillColor(), iconRes = R.drawable.stream_24px)
        view.setDotVisible(streamDotVisible())
        windowManager.addView(micView, micView.windowLayoutParams)
        micOverlayView = micView
        micView.setAppearance(fillColor = micFillColor(), iconRes = micIconRes())
    }

    @MainThread
    private fun removeStreamViews() {
        overlayView?.let { view -> runCatching { windowManager?.removeView(view) } }
        overlayView = null
        micOverlayView?.let { view -> runCatching { windowManager?.removeView(view) } }
        micOverlayView = null
    }

    /** The record button. Throws what WindowManager.addView throws. */
    @MainThread
    @RequiresApi(Build.VERSION_CODES.O)
    private fun addRecView() {
        if (recOverlayView != null) return
        val settingsData = appSettings.data.value
        val windowManager = requireWindowManager()
        val recView = OverlayView(
            context = this,
            windowManager = windowManager,
            initialX = if (settingsData.floatingRecButtonX >= 0) settingsData.floatingRecButtonX else OverlayView.defaultX(this),
            initialY = if (settingsData.floatingRecButtonY >= 0) settingsData.floatingRecButtonY else OverlayView.defaultRecY(this),
            iconRes = R.drawable.radio_button_checked_24px,
            contentDescription = getString(R.string.app_overlay_rec_button),
            onTap = ::onRecBubbleTap,
            onDragStart = ::showDismissTarget,
            onDragMove = ::onBubbleDragMove,
            onDragEnd = { x, y, cx, cy ->
                if (releasedOverDismiss(cx, cy)) {
                    XLog.d(getLog("onDragEnd", "Record button dragged to dismiss"))
                    // As for the stream button: gone at once, and the write must outlive a stop of the service.
                    recOverlayView?.visibility = View.GONE
                    launchDetachedIo("dismissRecButton") { appSettings.updateData { copy(floatingRecButtonEnabled = false) } }
                } else {
                    coroutineScope?.launch(Dispatchers.IO) { appSettings.updateData { copy(floatingRecButtonX = x, floatingRecButtonY = y) } }
                }
            }
        )

        windowManager.addView(recView, recView.windowLayoutParams)
        recOverlayView = recView
    }

    @MainThread
    private fun removeRecView() {
        recOverlayView?.let { view -> runCatching { windowManager?.removeView(view) } }
        recOverlayView = null
    }

    /**
     * A window we could not attach is NOT "the user asked for the bubble to go away": right after boot the
     * system may still be settling, and an overlay token can be missing for a moment. So this stops the
     * service and leaves the two floating-button settings alone - the next boot, app launch or
     * MY_PACKAGE_REPLACED brings the bubble back.
     *
     * The bounded valve against an endless attach-fail loop: after [MAX_ATTACH_FAILURES] consecutive
     * failures in this process, the decision is handed to [disableIfOverlayPermissionStillMissing], which
     * persists `false` only when a re-check says the overlay permission is genuinely gone.
     */
    @MainThread
    private fun onAttachFailed() {
        val failures = attachFailures.incrementAndGet()
        if (failures >= MAX_ATTACH_FAILURES) {
            XLog.w(getLog("onAttachFailed", "$failures consecutive failures. Re-checking the permission."))
            disableIfOverlayPermissionStillMissing()
        } else {
            XLog.w(getLog("onAttachFailed", "Attach failed ($failures/$MAX_ATTACH_FAILURES). Stopping, settings untouched."))
        }
        stopSelf()
    }

    @MainThread
    private fun detachOverlayViews() {
        removeStreamViews()
        removeRecView()
        hideDismissTarget()
    }

    // --- Drag-to-dismiss target (Signal/Messenger chat-head style) ------------

    @MainThread
    private fun showDismissTarget() {
        if (dismissTargetView != null) return
        val target = DismissTargetView(this)
        runCatching { windowManager?.addView(target, target.windowLayoutParams) }
            .onSuccess { dismissTargetView = target }
            .onFailure { XLog.w(getLog("showDismissTarget", "Failed: ${it.message}"), it) }
    }

    @MainThread
    private fun onBubbleDragMove(centerX: Float, centerY: Float) {
        dismissTargetView?.updateForBubble(centerX, centerY)
    }

    /** True when the bubble was released over the dismiss target; also hides it. */
    @MainThread
    private fun releasedOverDismiss(centerX: Float, centerY: Float): Boolean {
        val over = dismissTargetView?.updateForBubble(centerX, centerY) == true
        hideDismissTarget()
        return over
    }

    @MainThread
    private fun hideDismissTarget() {
        dismissTargetView?.let { view -> runCatching { windowManager?.removeView(view) } }
        dismissTargetView = null
    }

    @MainThread
    private fun onBubbleTap() {
        XLog.d(getLog("onBubbleTap", "streaming: $currentStreaming"))
        if (currentStreaming) streamingModulesManager.activeModuleStateFlow.value?.stopStream("OverlayService")
        else startStreamInBackgroundOrViaActivity()
    }

    @MainThread
    private fun onMicBubbleTap() {
        XLog.d(getLog("onMicBubbleTap", "micState: $currentMicState"))
        val module = streamingModulesManager.activeModuleStateFlow.value ?: return
        if (currentMicState == StreamingModule.MicState.UNAVAILABLE) return

        // OFF = currently muted, so a tap unmutes; unmuting may need to (re)start
        // audio capture, which requires the microphone permission.
        val unmuting = currentMicState == StreamingModule.MicState.OFF
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (unmuting && audioPermissionGranted.not()) {
            XLog.i(getLog("onMicBubbleTap", "RECORD_AUDIO not granted. Opening app."))
            startSingleActivity()
            return
        }

        coroutineScope?.launch {
            val appliedLive = runCatching { module.toggleMic() }
                .onFailure { XLog.w(getLog("onMicBubbleTap", "toggleMic failed: ${it.message}"), it) }
                .getOrDefault(true)
            if (appliedLive.not()) {
                XLog.d(getLog("onMicBubbleTap", "Restarting stream to apply mic change"))
                module.stopStream("OverlayServiceMicToggle")
                val stopped = withTimeoutOrNull(5.seconds) { module.isStreaming.first { streaming -> streaming.not() } } != null
                if (stopped) {
                    delay(300.milliseconds) // Let the module settle out of its busy state before restarting.
                    startStreamInBackgroundOrViaActivity()
                } else {
                    XLog.w(getLog("onMicBubbleTap", "Stream did not stop in time. Not restarting."))
                }
            }
        }
    }

    // On API < 34 either module (RTSP or WebRTC) can reuse a MediaProjection permission granted earlier in
    // this process, so the stream is restarted silently in the background. First start and Android 14+
    // (fresh consent required per session) go through SingleActivity, which shows the system consent dialog.
    @MainThread
    private fun startStreamInBackgroundOrViaActivity() {
        val module = streamingModulesManager.activeModuleStateFlow.value
        if (module != null && module.canStartStreamFromBackground()) {
            XLog.d(getLog("startStreamInBackgroundOrViaActivity", "Restarting stream with cached projection permission"))
            runCatching { module.startStream("OverlayService") }
                .onFailure {
                    XLog.w(getLog("startStreamInBackgroundOrViaActivity", "Background start failed: ${it.message}"), it)
                    startSingleActivity(SingleActivity.EXTRA_AUTO_START_STREAM)
                }
        } else {
            startSingleActivity(SingleActivity.EXTRA_AUTO_START_STREAM)
        }
    }

    @MainThread
    private fun onRecBubbleTap() {
        val module = streamingModulesManager.activeModuleStateFlow.value ?: return
        if (module.supportsRecording.not()) return
        val tap = RecordBubbleTap.decide(
            state = recordingController.state.value,
            startBlocker = recordingController::startBlocker,
            canStartFromBackground = module::canStartRecordingFromBackground
        )
        XLog.d(getLog("onRecBubbleTap", "$tap"))
        when (tap) {
            RecordBubbleTap.STOP -> module.stopRecording("OverlayService")
            RecordBubbleTap.NONE -> Unit
            RecordBubbleTap.OPEN_FOLDER_SETTING -> {
                recordingController.keepStartBlocker()
                startSingleActivity(SingleActivity.EXTRA_OPEN_RECORDING_FOLDER)
            }

            RecordBubbleTap.START_IN_BACKGROUND -> runCatching { module.startRecording("OverlayService") }
                .onFailure {
                    XLog.w(getLog("onRecBubbleTap", "Background start failed: ${it.message}"), it)
                    startSingleActivity(SingleActivity.EXTRA_AUTO_START_RECORDING)
                }

            RecordBubbleTap.START_VIA_APP, RecordBubbleTap.SHOW_BLOCKER_IN_APP ->
                startSingleActivity(SingleActivity.EXTRA_AUTO_START_RECORDING)
        }
    }

    /**
     * Opens the app with [extra]: a start of streaming or recording carries a one-time token of [overlayAutoStart], any other extra is
     * set to true.
     */
    private fun startSingleActivity(extra: String? = null) {
        val intent = SingleActivity.getIntent(applicationContext)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        when (extra) {
            null -> Unit
            SingleActivity.EXTRA_AUTO_START_STREAM -> intent.putExtra(extra, overlayAutoStart.issue(OverlayAutoStart.Action.STREAM))
            SingleActivity.EXTRA_AUTO_START_RECORDING -> intent.putExtra(extra, overlayAutoStart.issue(OverlayAutoStart.Action.RECORDING))
            else -> intent.putExtra(extra, true)
        }
        runCatching { startActivity(intent) }
            .onFailure { XLog.w(getLog("startSingleActivity", "Failed: ${it.message}"), it) }
    }

    /**
     * Turns BOTH floating-button settings off and stops. ONLY for "the user asked for all of this to stop":
     * the notification's Hide action, or a pairing that is gone (the buttons cannot work without one, so the
     * switches follow reality). A bubble dragged onto the dismiss target turns off its own switch only, in its
     * drag handler. Never for something we merely
     * could not do right now - a window that would not attach goes to [onAttachFailed], a permission that
     * reads as missing to [disableIfOverlayPermissionStillMissing].
     */
    private fun disableAndStop() {
        XLog.d(getLog("disableAndStop"))
        launchDetachedIo("disableAndStop") {
            appSettings.updateData { copy(floatingButtonEnabled = false, floatingRecButtonEnabled = false) }
        }
        stopSelf()
    }

    /**
     * Fire-and-forget IO work that has to outlive [stopSelf] (its own scope, not [coroutineScope]) and
     * must never crash the process: it is the write, not the service, that has to finish.
     */
    private fun launchDetachedIo(tag: String, block: suspend () -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { block() }.onFailure { XLog.e(getLog(tag, "Failed: ${it.message}"), it) }
        }
    }

    /**
     * Turns both floating-button settings off ONLY when the overlay permission is genuinely missing:
     * it first waits for the settings to load and then re-reads the permission. This service can be
     * the first component of a boot-started process, and a single early false reading used to turn the
     * user's floating button off for good - one wrong read, a setting lost with no way to tell why.
     * Deliberately outlives [stopSelf] (see [launchDetachedIo]), since it is the write, not the service,
     * that has to finish.
     */
    private fun disableIfOverlayPermissionStillMissing() {
        launchDetachedIo("disableIfOverlayPermissionStillMissing") {
            if (appSettings.awaitLoaded(SETTINGS_LOAD_TIMEOUT).not()) {
                XLog.w(getLog("disableIfOverlayPermissionStillMissing", "Settings not loaded. Leaving them alone."))
                return@launchDetachedIo
            }
            if (Settings.canDrawOverlays(this@OverlayService)) {
                XLog.i(getLog("disableIfOverlayPermissionStillMissing", "Permission is there after all. Keeping the setting."))
                return@launchDetachedIo
            }
            if (appSettings.data.value.anyFloatingButtonEnabled.not()) return@launchDetachedIo

            XLog.i(getLog("disableIfOverlayPermissionStillMissing", "Overlay permission missing. Turning the floating buttons off."))
            appSettings.updateData { copy(floatingButtonEnabled = false, floatingRecButtonEnabled = false) }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channelName = getString(R.string.app_overlay_notification_channel)
            NotificationChannel(CHANNEL_OVERLAY, channelName, NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableLights(false)
                enableVibration(false)
                setShowBadge(false)
            }.let { getSystemService(NotificationManager::class.java).createNotificationChannel(it) }
        }
    }

    private var notificationContentRes: Int = R.string.app_overlay_notification_content

    /** The notification names what the buttons on screen do. Before the settings load it has the stream text. */
    @MainThread
    private fun updateNotification(streamEnabled: Boolean, recEnabled: Boolean) {
        val contentRes = when {
            streamEnabled && recEnabled -> R.string.app_overlay_notification_content_both
            recEnabled -> R.string.app_overlay_notification_content_rec
            else -> R.string.app_overlay_notification_content
        }
        if (contentRes == notificationContentRes) return
        notificationContentRes = contentRes
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification()) }
            .onFailure { XLog.w(getLog("updateNotification", "Failed: ${it.message}"), it) }
    }

    private fun createNotification(): Notification {
        val contentPendingIntent =
            PendingIntent.getActivity(this, 3, SingleActivity.getIntent(this), PendingIntent.FLAG_IMMUTABLE)
        val hidePendingIntent =
            PendingIntent.getService(this, 4, getHideIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        return NotificationCompat.Builder(this, CHANNEL_OVERLAY)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentTitle(getString(R.string.app_overlay_notification_title))
            .setContentText(getString(notificationContentRes))
            .setSmallIcon(R.drawable.ic_notification_small_24dp)
            .setContentIntent(contentPendingIntent)
            .addAction(NotificationCompat.Action(null, getString(R.string.app_overlay_notification_hide), hidePendingIntent))
            .build()
    }
}
