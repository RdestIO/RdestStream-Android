package info.dvkr.screenstream

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModule
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.localrecording.RecordingFolderRequest
import info.dvkr.screenstream.overlay.OverlayAutoStart
import info.dvkr.screenstream.overlay.OverlayService
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.ui.ScreenStreamContent
import info.dvkr.screenstream.ui.preview.UsbGrabberPreviewViewModel
import info.dvkr.screenstream.ui.preview.leaveFullScreenForAnother
import info.dvkr.screenstream.ui.recordings.RecordingsScreenRequest
import info.dvkr.screenstream.ui.tabs.preview.PreviewTabRequest
import info.dvkr.screenstream.ui.theme.ScreenStreamTheme
import info.dvkr.screenstream.update.AppUpdateController
import info.dvkr.screenstream.viewer.StreamPreviewController
import info.dvkr.screenstream.viewer.leaveFullScreenForAnother
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

public class SingleActivity : AppUpdateActivity() {

    internal companion object {
        private const val MODULE_START_MAX_ATTEMPTS = 5

        // UsbGrabberSource.open() gives up after 10 s once the USB permission is held; a little on top of that.
        private val AUTO_START_GRABBER_GRACE = 15.seconds

        // Both auto-start extras carry a token of OverlayAutoStart.issue; anything else in them starts nothing.
        internal const val EXTRA_AUTO_START_STREAM = "info.dvkr.screenstream.EXTRA_AUTO_START_STREAM"

        // The record bubble: a start that needs the system consent, and "no usable folder" (Settings, at the folder).
        internal const val EXTRA_AUTO_START_RECORDING = "info.dvkr.screenstream.EXTRA_AUTO_START_RECORDING"
        internal const val EXTRA_OPEN_RECORDING_FOLDER = "info.dvkr.screenstream.EXTRA_OPEN_RECORDING_FOLDER"

        // The floating window's "Full screen": the grabber's full-screen preview opens over whatever the app shows.
        internal const val EXTRA_OPEN_USB_GRABBER_PREVIEW = "info.dvkr.screenstream.EXTRA_OPEN_USB_GRABBER_PREVIEW"

        // The upload error notification: the Recordings screen opens over whatever the app shows.
        internal const val EXTRA_OPEN_RECORDINGS = "info.dvkr.screenstream.EXTRA_OPEN_RECORDINGS"

        // The browser's return from logging in or out (AuthRedirectActivity): the Preview tab.
        internal const val EXTRA_OPEN_PREVIEW_TAB = "info.dvkr.screenstream.EXTRA_OPEN_PREVIEW_TAB"

        // The stream preview's notification: the preview on full screen, over whatever the app shows.
        internal const val EXTRA_OPEN_STREAM_PREVIEW = "info.dvkr.screenstream.EXTRA_OPEN_STREAM_PREVIEW"

        internal fun getIntent(context: Context): Intent = Intent(context, SingleActivity::class.java)
    }

    private val streamingModulesManager: StreamingModuleManager by inject(mode = LazyThreadSafetyMode.NONE)
    private val appSettings: AppSettings by inject(mode = LazyThreadSafetyMode.NONE)
    private val pairingSettings: PairingSettings by inject(mode = LazyThreadSafetyMode.NONE)
    private val overlayAutoStart: OverlayAutoStart by inject(mode = LazyThreadSafetyMode.NONE)
    private val recordingFolderRequest: RecordingFolderRequest by inject(mode = LazyThreadSafetyMode.NONE)
    private val recordingsScreenRequest: RecordingsScreenRequest by inject(mode = LazyThreadSafetyMode.NONE)
    private val previewTabRequest: PreviewTabRequest by inject(mode = LazyThreadSafetyMode.NONE)
    private val appUpdateController: AppUpdateController by inject(mode = LazyThreadSafetyMode.NONE)
    private val streamPreviewController: StreamPreviewController by inject(mode = LazyThreadSafetyMode.NONE)
    // The same instance the composition gets from koinViewModel(): this activity is the store owner of both.
    private val usbGrabberPreviewViewModel: UsbGrabberPreviewViewModel by viewModel()
    private var deferredModuleId: StreamingModule.Id? = null
    private var moduleStartInProgress: StreamingModule.Id? = null

    // When the app was brought to the foreground only to show the MediaProjection
    // consent for a floating-button start, return to the user's previous app once
    // streaming actually begins (chat-head style). Set from EXTRA_AUTO_START_STREAM.
    private var returnToPreviousAppAfterAutoStart: Boolean = false
    // True once the consent dialog has been shown (activity paused) for the pending
    // auto-start, so a return-from-consent WITHOUT streaming (user cancelled) can drop
    // the stale flag — otherwise a later manual start would wrongly send us to the back.
    private var autoStartConsentShown: Boolean = false
    private var isStreamingNow: Boolean = false
    private var autoStartGraceJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        XLog.d(this@SingleActivity.getLog("onCreate", "Bug workaround: ${window.decorView}"))
        super.onCreate(savedInstanceState)

        setContent {
            ScreenStreamTheme {
                ScreenStreamContent(updateFlow = updateFlow)
            }
        }
        AppReview.startTracking(activity = this, streamingModulesManager = streamingModulesManager)

        // In-app update. The app being resumed is what drives the automatic check; the once-per-24 h
        // guard lives in AppUpdateController (UpdatePolicy.isCheckDue), so this observer stays a plain
        // "we are in the foreground again" signal. A resume is also where an install that was waiting on
        // the "install unknown apps" consent is finished. Deliberately NOT gated on streaming: a check is
        // a single small public GET. The DOWNLOAD is what the controller refuses while a stream is live
        // (AppUpdateController.canDownload).
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) appUpdateController.onAppResumed(this)
        })

        consumeAutoStartStreamExtra(intent)
        consumeRecordingExtras(intent)
        // Not on a recreation: the intent still carries the extra after a process death, and the full screen's own
        // saved state already says whether it was open.
        if (savedInstanceState == null) consumeOpenUsbGrabberPreviewExtra(intent, firstFrame = true)
        // Not on a recreation either: after a process death the extra would open the screen the user may have closed.
        if (savedInstanceState == null) consumeOpenRecordingsExtra(intent)
        // Not on a recreation: the tab the user picked since is restored.
        if (savedInstanceState == null) consumeOpenPreviewTabExtra(intent)
        // Not on a recreation: the preview the extra named may have been closed since.
        if (savedInstanceState == null) consumeOpenStreamPreviewExtra(intent, firstFrame = true)

        if (OverlayService.isSupported) {
            // Both stores publish their compiled-in defaults ("button off", "not paired") until DataStore
            // has read the file, and `enabled.not()` below STOPS OverlayService: acting on that first
            // emission of a cold process would kill the bubble the boot receiver had just started. So this
            // waits for the same `loaded` signal every other reader waits for, and emits nothing until then.
            combine(
                appSettings.loaded, pairingSettings.loaded, appSettings.data, pairingSettings.data
            ) { appLoaded, pairingLoaded, appData, pairingData ->
                if (appLoaded && pairingLoaded) appData.anyFloatingButtonEnabled to pairingData.deviceToken.isNotBlank()
                else null
            }
                .filterNotNull()
                .distinctUntilChanged()
                .onEach { (enabled, paired) ->
                    when {
                        enabled && paired && Settings.canDrawOverlays(this) ->
                            ContextCompat.startForegroundService(this, OverlayService.getIntent(this))

                        enabled.not() -> stopService(OverlayService.getIntent(this))

                        else -> Unit
                    }
                }
                .flowWithLifecycle(lifecycle, minActiveState = Lifecycle.State.RESUMED)
                .launchIn(lifecycleScope)

            // The flow above only reacts to (enabled, paired) changes. If OverlayService was stopped or killed
            // while the pair stayed unchanged, the bubble would never come back. startForegroundService is
            // idempotent, so re-invoking it on every ON_RESUME reliably restores the overlay.
            lifecycle.addObserver(LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) startOverlayServiceIfNeeded()
            })
        }

        // Chat-head return: after a floating-button start, once the stream is actually
        // live, send this task to the back so the user lands back in the app they came
        // from (e.g. the camera). Only fires for floating-button starts (the flag is set
        // from EXTRA_AUTO_START_STREAM), not for manual in-app starts. Never out of the
        // grabber's full-screen preview: the user is watching the app itself then.
        streamingModulesManager.activeModuleStateFlow
            .flatMapLatest { it?.isStreaming ?: flowOf(false) }
            .distinctUntilChanged()
            .onEach { streaming ->
                isStreamingNow = streaming
                if (streaming && returnToPreviousAppAfterAutoStart) {
                    clearAutoStartReturn()
                    if (usbGrabberPreviewViewModel.fullScreen.value) {
                        XLog.d(this@SingleActivity.getLog("autoStartReturn", "Stream live; full-screen preview open, staying"))
                    } else {
                        XLog.d(this@SingleActivity.getLog("autoStartReturn", "Stream live; returning to previous app"))
                        moveTaskToBack(true)
                    }
                }
            }
            .catch { XLog.e(this@SingleActivity.getLog("autoStartReturn.catch: ${it.message}"), it) }
            .launchIn(lifecycleScope)

        // Drop a stale return flag: if the app comes back from the consent dialog and
        // the stream did NOT start (user cancelled/denied), clear it after a short grace
        // so a later manual "Start stream" doesn't send the app to the background.
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE ->
                    if (returnToPreviousAppAfterAutoStart) autoStartConsentShown = true

                Lifecycle.Event.ON_RESUME ->
                    if (returnToPreviousAppAfterAutoStart && autoStartConsentShown) {
                        autoStartGraceJob?.cancel()
                        // grant -> streaming is ~100 ms; well within 1.5 s. A grabber start that waited for its
                        // CAMERA/USB dialogs still has to open the device (up to 10 s) once they are answered.
                        val grace = if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER) {
                            AUTO_START_GRABBER_GRACE
                        } else {
                            1500.milliseconds
                        }
                        autoStartGraceJob = lifecycleScope.launch {
                            delay(grace)
                            if (returnToPreviousAppAfterAutoStart && isStreamingNow.not()) {
                                XLog.d(this@SingleActivity.getLog("autoStartReturn", "Consent resolved without streaming; dropping stale return"))
                                clearAutoStartReturn()
                            }
                        }
                    }

                else -> Unit
            }
        })

        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event != Lifecycle.Event.ON_START && event != Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver
            val moduleId = deferredModuleId ?: return@LifecycleEventObserver
            when {
                streamingModulesManager.selectedModuleId() != moduleId -> deferredModuleId = null
                streamingModulesManager.isActive(moduleId) -> deferredModuleId = null
                moduleStartInProgress != null -> Unit
                else -> {
                    XLog.i(this@SingleActivity.getLog("deferredModuleStart", "retry module=$moduleId event=$event"))
                    lifecycleScope.launch { startModuleWithCheck(moduleId) }
                }
            }
        })

        appSettings.data.map { it.nightMode }
            .distinctUntilChanged()
            .onEach { if (AppCompatDelegate.getDefaultNightMode() != it) AppCompatDelegate.setDefaultNightMode(it) }
            .launchIn(lifecycleScope)

        streamingModulesManager.selectedModuleIdFlow
            .onStart { XLog.d(this@SingleActivity.getLog("selectedModuleIdFlow.onStart")) }
            .onEach { moduleId ->
                if (streamingModulesManager.isActive(moduleId)) return@onEach
                XLog.i(this@SingleActivity.getLog("selectedModuleIdFlow.onEach:", "$moduleId"))
                startModuleWithCheck(moduleId)
            }
            .catch {
                if (it is IllegalStateException) XLog.i(this@SingleActivity.getLog("selectedModuleIdFlow.catch: ${it.message}"), it)
                else throw it
            }
            .onCompletion { cause ->
                if (cause == null || cause is CancellationException) XLog.d(this@SingleActivity.getLog("selectedModuleIdFlow.onCompletion"))
                else XLog.e(this@SingleActivity.getLog("selectedModuleIdFlow.onCompletion: ${cause.message}"), cause)
            }
            .flowWithLifecycle(lifecycle, minActiveState = Lifecycle.State.RESUMED)
            .launchIn(lifecycleScope)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeAutoStartStreamExtra(intent)
        consumeRecordingExtras(intent)
        consumeOpenUsbGrabberPreviewExtra(intent, firstFrame = false)
        consumeOpenRecordingsExtra(intent)
        consumeOpenPreviewTabExtra(intent)
        consumeOpenStreamPreviewExtra(intent, firstFrame = false)
        setIntent(intent)
    }

    /**
     * Leaves the app for a floating window: the task goes to the back, so the user lands where they were before it.
     * A floating-button start still waiting to return there is dropped - the user has just left anyway, and the flag
     * would otherwise send the app to the back once more on a later start.
     */
    internal fun moveToBackForFloatingWindow() {
        clearAutoStartReturn()
        moveTaskToBack(true)
    }

    /**
     * [firstFrame]: the activity has not composed yet. Both full screens would open in its first frame, where the stream's, composed
     * later, would win: the one asked for here takes over first. Later the full screen that opens replaces the other by itself.
     */
    private fun consumeOpenUsbGrabberPreviewExtra(intent: Intent?, firstFrame: Boolean) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_USB_GRABBER_PREVIEW, false) == true) {
            XLog.d(this@SingleActivity.getLog("consumeOpenUsbGrabberPreviewExtra"))
            intent.removeExtra(EXTRA_OPEN_USB_GRABBER_PREVIEW)
            if (firstFrame && streamPreviewController.fullScreen.value) streamPreviewController.leaveFullScreenForAnother(this)
            usbGrabberPreviewViewModel.openFullScreen()
        }
    }

    private fun consumeOpenRecordingsExtra(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_RECORDINGS, false) == true) {
            XLog.d(this@SingleActivity.getLog("consumeOpenRecordingsExtra"))
            intent.removeExtra(EXTRA_OPEN_RECORDINGS)
            recordingsScreenRequest.open()
        }
    }

    private fun consumeOpenPreviewTabExtra(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_PREVIEW_TAB, false) == true) {
            XLog.d(this@SingleActivity.getLog("consumeOpenPreviewTabExtra"))
            intent.removeExtra(EXTRA_OPEN_PREVIEW_TAB)
            previewTabRequest.request()
        }
    }

    /** [firstFrame]: as for [consumeOpenUsbGrabberPreviewExtra]. */
    private fun consumeOpenStreamPreviewExtra(intent: Intent?, firstFrame: Boolean) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_STREAM_PREVIEW, false) == true) {
            XLog.d(this@SingleActivity.getLog("consumeOpenStreamPreviewExtra"))
            intent.removeExtra(EXTRA_OPEN_STREAM_PREVIEW)
            if (firstFrame && usbGrabberPreviewViewModel.fullScreen.value) usbGrabberPreviewViewModel.leaveFullScreenForAnother(this)
            streamPreviewController.showFullScreen()
        }
    }

    // Needs no `loaded` gate: it only ever STARTS the service, never stops it and never writes, so a
    // not-yet-loaded read can at worst skip one start - and the (gated) collector above performs it as
    // soon as the real values land.
    private fun startOverlayServiceIfNeeded() {
        if (appSettings.data.value.anyFloatingButtonEnabled &&
            pairingSettings.data.value.deviceToken.isNotBlank() &&
            Settings.canDrawOverlays(this)
        ) {
            ContextCompat.startForegroundService(this, OverlayService.getIntent(this))
        }
    }

    /** The token of [EXTRA_AUTO_START_STREAM] or [EXTRA_AUTO_START_RECORDING], removed from [intent]; true when the overlay issued it. */
    private fun redeemAutoStart(intent: Intent?, extra: String, action: OverlayAutoStart.Action): Boolean {
        if (intent?.hasExtra(extra) != true) return false
        val token = runCatching { intent.getStringExtra(extra) }.getOrNull()
        intent.removeExtra(extra)
        return overlayAutoStart.redeem(token, action).also { redeemed ->
            if (!redeemed) XLog.w(this@SingleActivity.getLog("redeemAutoStart", "Ignored: $extra without a token of the floating button"))
        }
    }

    private fun consumeAutoStartStreamExtra(intent: Intent?) {
        if (redeemAutoStart(intent, EXTRA_AUTO_START_STREAM, OverlayAutoStart.Action.STREAM)) {
            XLog.d(this@SingleActivity.getLog("consumeAutoStartStreamExtra"))
            autoStartGraceJob?.cancel()
            autoStartConsentShown = false
            returnToPreviousAppAfterAutoStart = true
            overlayAutoStart.request()
            if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER) {
                // A grabber start shows no consent dialog, so the ON_RESUME grace below never runs when it fails
                // outright (grabber unplugged, open error): the flag would stay set and send a later manual start
                // to the back. Drop it once the start has had its whole budget. A permission dialog pausing the
                // activity hands over to the ON_RESUME grace (which cancels this job on return) - and while such a
                // dialog is still up, this job must not decide anything.
                autoStartGraceJob = lifecycleScope.launch {
                    delay(AUTO_START_GRABBER_GRACE)
                    if (returnToPreviousAppAfterAutoStart && autoStartConsentShown.not() && isStreamingNow.not()) {
                        XLog.d(this@SingleActivity.getLog("autoStartReturn", "Grabber start did not go live; dropping stale return"))
                        clearAutoStartReturn()
                    }
                }
            }
        }
    }

    // No return to the previous app here: that stays tied to a stream going live (see the isStreaming collector).
    private fun consumeRecordingExtras(intent: Intent?) {
        if (redeemAutoStart(intent, EXTRA_AUTO_START_RECORDING, OverlayAutoStart.Action.RECORDING)) {
            XLog.d(this@SingleActivity.getLog("consumeRecordingExtras", "Auto-start recording"))
            overlayAutoStart.requestRecording()
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_RECORDING_FOLDER, false) == true) {
            XLog.d(this@SingleActivity.getLog("consumeRecordingExtras", "Open the recording folder setting"))
            intent.removeExtra(EXTRA_OPEN_RECORDING_FOLDER)
            recordingFolderRequest.request()
        }
    }

    /** Clears all state of a pending "return to previous app after start" request. */
    private fun clearAutoStartReturn() {
        returnToPreviousAppAfterAutoStart = false
        autoStartConsentShown = false
        autoStartGraceJob?.cancel()
        autoStartGraceJob = null
    }

    private suspend fun startModuleWithCheck(moduleId: StreamingModule.Id) {
        if (moduleStartInProgress != null) {
            if (streamingModulesManager.selectedModuleId() == moduleId) deferredModuleId = moduleId
            return
        }
        moduleStartInProgress = moduleId
        try {
            for (attempt in 0..MODULE_START_MAX_ATTEMPTS) {
                if (streamingModulesManager.selectedModuleId() != moduleId) {
                    if (deferredModuleId == moduleId) deferredModuleId = null
                    return
                }

                val lifecycleState = lifecycle.currentState
                val importance = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
                val canStartService = lifecycleState.isAtLeast(Lifecycle.State.RESUMED) &&
                        importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_TOP_SLEEPING &&
                        importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE

                val message = "module=$moduleId state=$lifecycleState importance=$importance attempt=$attempt"
                if (canStartService) {
                    try {
                        streamingModulesManager.startModule(moduleId, this)
                        if (deferredModuleId == moduleId) deferredModuleId = null
                    } catch (cause: StreamingModule.StartBlockedException) {
                        deferredModuleId = moduleId
                        XLog.i(this@SingleActivity.getLog("startModuleWithCheck", "blocked $message"), cause)
                    }
                    return
                }

                if (attempt >= MODULE_START_MAX_ATTEMPTS) {
                    deferredModuleId = moduleId
                    XLog.i(this@SingleActivity.getLog("startModuleWithCheck", "deferred $message"))
                    return
                }

                delay(75.milliseconds)
            }
        } finally {
            if (moduleStartInProgress == moduleId) moduleStartInProgress = null
            deferredModuleId
                ?.takeIf { it != moduleId && it == streamingModulesManager.selectedModuleId() && streamingModulesManager.isActive(it).not() }
                ?.let { lifecycleScope.launch { startModuleWithCheck(it) } }
        }
    }
}
