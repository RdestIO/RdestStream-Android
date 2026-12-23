package info.dvkr.screenstream.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.awaitLoaded
import info.dvkr.screenstream.overlay.OverlayService
import info.dvkr.screenstream.pairing.PairingSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.GlobalContext
import kotlin.time.Duration.Companion.seconds

/**
 * Brings the floating bubble back after a reboot (and after the app is updated in place), with NO UI:
 * the app ends up "running and one tap away", never "streaming".
 *
 * A tap on the bubble then does exactly what it does at any other time - OverlayService decides between
 * a silent background restart (API < 34, MediaProjection consent still cached in this process) and
 * routing through SingleActivity for a fresh consent. Right after boot the process is new, so there is
 * no cached consent and the first tap always goes through the consent dialog. Nothing here changes that.
 *
 * WHY ONLY THE BUBBLE - do not "improve" this into starting the stream:
 * - BOOT_COMPLETED is one of the documented exemptions from the Android 12+ ban on starting a
 *   foreground service from the background, so OverlayService (`specialUse`) may legally be started
 *   here: `specialUse` is not on the list of types the platform refuses during boot.
 * - A `mediaProjection` service is a different story: screen capture always needs a per-session user
 *   consent (and on Android 14+ the consent cannot be reused at all), and `mediaProjection` and
 *   `microphone` services cannot be started from a BOOT_COMPLETED receiver. A boot path that tried to
 *   stream would have to open an Activity in the user's face and would still fail the consent - which
 *   is exactly what the product decision rules out.
 *
 * Every path is best-effort and silent: when a condition does not hold it logs the reason and does
 * nothing. It never starts an Activity, never starts a streaming module, never touches the consent
 * flow, and never writes a setting.
 *
 * WHAT THE CATCHES HERE DO AND DO NOT COVER: they cover this receiver's own work - reading the settings
 * and asking for the service to start - so nothing thrown here reaches the system's broadcast dispatch.
 * They do NOT cover OverlayService: startForegroundService() only queues the start and returns at once,
 * so the service's onCreate/onStartCommand run later, on the main thread, with no receiver on the stack.
 * That path guards itself (see OverlayService.onCreate), and it has to - a throw there would crash the
 * process during boot no matter what this receiver does.
 */
public class BootCompletedReceiver : BroadcastReceiver() {

    private companion object {
        // A broadcast receiver has roughly 10 s to finish before the system calls it an ANR, and
        // goAsync() extends the life of the process, not that budget. Everything below is capped well
        // inside it, and the settings wait - the only genuinely slow step - gets most of it.
        private val WORK_TIMEOUT = 8.seconds
        private val SETTINGS_LOAD_TIMEOUT = 6.seconds
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        // MY_PACKAGE_REPLACED: an in-app update stops the process, so the bubble has to come back the
        // same way it does after a reboot.
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            XLog.w(getLog("onReceive", "Unexpected action: $action. Ignoring."))
            return
        }
        XLog.i(getLog("onReceive", "$action"))

        // Keeps the process alive while the settings load. Never let a failure here throw into the
        // system's broadcast dispatch.
        val pendingResult = runCatching { goAsync() }
            .onFailure { XLog.w(getLog("onReceive", "goAsync failed: ${it.message}"), it) }
            .getOrNull()
        val appContext = context.applicationContext

        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                withTimeoutOrNull(WORK_TIMEOUT) { startOverlayIfWanted(appContext) }
                    ?: XLog.w(getLog("onReceive", "Gave up after $WORK_TIMEOUT. Nothing started."))
            } catch (cause: Throwable) {
                // Boot is the worst possible moment to crash: the user is not looking, and a crash loop
                // here would be blamed on the device. Swallow everything this receiver does, loudly -
                // what OverlayService does after the start request is queued is beyond reach from here.
                XLog.e(getLog("onReceive", "Failed: ${cause.message}"), cause)
            } finally {
                // Must happen on every path, or the system logs a dropped broadcast and may kill us.
                runCatching { pendingResult?.finish() }
                    .onFailure { XLog.w(getLog("onReceive", "finish failed: ${it.message}"), it) }
            }
        }
    }

    /**
     * Starts [OverlayService] only when all four conditions hold: the overlay is supported by this API
     * level, the floating-button setting is on, the device is paired, and "display over other apps" is
     * granted - the same set SingleActivity uses, evaluated here without an Activity.
     */
    private suspend fun startOverlayIfWanted(context: Context) {
        if (OverlayService.isSupported.not()) {
            XLog.i(getLog("startOverlayIfWanted", "Overlay needs API 26+. Nothing to do."))
            return
        }

        // Koin is started in Application.onCreate (BaseApp), which the framework always runs before it
        // delivers a broadcast to this process, so the instances exist. Resolved defensively anyway:
        // a missing container must not crash the boot.
        val koin = runCatching { GlobalContext.get() }
            .onFailure { XLog.e(getLog("startOverlayIfWanted", "Koin not available: ${it.message}"), it) }
            .getOrNull() ?: return
        val stores = runCatching { koin.get<AppSettings>() to koin.get<PairingSettings>() }
            .onFailure { XLog.e(getLog("startOverlayIfWanted", "Settings not available: ${it.message}"), it) }
            .getOrNull() ?: return
        val (appSettings, pairingSettings) = stores

        // Both stores publish their DEFAULTS ("button off", "not paired") until DataStore has read the
        // file. At boot that read has certainly not happened yet, so waiting is the whole reason this
        // receiver needs goAsync(). A timeout means "unknown", and unknown means do nothing.
        val loaded = coroutineScope {
            val settingsLoaded = async { appSettings.awaitLoaded(SETTINGS_LOAD_TIMEOUT) }
            val pairingLoaded = async { pairingSettings.awaitLoaded(SETTINGS_LOAD_TIMEOUT) }
            settingsLoaded.await() && pairingLoaded.await()
        }
        if (loaded.not()) {
            XLog.w(getLog("startOverlayIfWanted", "Settings not loaded in $SETTINGS_LOAD_TIMEOUT. Nothing started."))
            return
        }

        val floatingButtonEnabled = appSettings.data.value.anyFloatingButtonEnabled
        val paired = pairingSettings.data.value.deviceToken.isNotBlank()
        val canDrawOverlays = Settings.canDrawOverlays(context)

        when {
            floatingButtonEnabled.not() ->
                XLog.i(getLog("startOverlayIfWanted", "Floating buttons are off. Nothing to do."))

            paired.not() ->
                XLog.i(getLog("startOverlayIfWanted", "Device is not paired. Nothing to do."))

            // Nothing is written here: turning the setting off is OverlayService's decision, made after
            // its own re-check, so a revoked-then-restored permission cannot cost the user the setting.
            canDrawOverlays.not() ->
                XLog.i(getLog("startOverlayIfWanted", "No 'display over other apps' permission. Nothing to do."))

            else -> {
                XLog.i(getLog("startOverlayIfWanted", "Starting the floating button."))
                // Catches only what the START REQUEST itself can throw (a background-start restriction,
                // for instance). It returns immediately, so everything OverlayService then does happens
                // outside this block - the service stops itself on failure rather than crashing.
                runCatching { ContextCompat.startForegroundService(context, OverlayService.getIntent(context)) }
                    .onFailure { XLog.e(getLog("startOverlayIfWanted", "Start request failed: ${it.message}"), it) }
            }
        }
    }
}
