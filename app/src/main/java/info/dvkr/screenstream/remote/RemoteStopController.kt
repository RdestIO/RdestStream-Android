package info.dvkr.screenstream.remote

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.remote.RemoteStopMarkerTracker
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.pairing.PairingApiError
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.recording.RecordingController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Delivers the server's remote "stop stream" command to the phone.
 *
 * App-scoped singleton: while a stream is running it polls
 * `GET /devices/me/state` and, when the returned marker changes versus the last
 * value this PROCESS observed (see [RemoteStopMarkerTracker] — the memory must
 * not be per-poll-run, or a stream that starts during an outage adopts the
 * operator's press as its own baseline), gracefully stops the active module. The
 * process stays alive in the background because streaming runs a foreground
 * service, so this works regardless of the floating button feature.
 *
 * Idempotency is a value-compare (not a clock-compare), so it is immune to
 * phone/server clock skew and a stale command from a previous session never
 * stops a fresh one. Network errors never stop the stream — only a fresh,
 * changed marker (or a token revocation) does.
 */
internal class RemoteStopController(
    private val streamingModulesManager: StreamingModuleManager,
    private val pairingSettings: PairingSettings,
    private val pairingApi: PairingApi,
    private val serverRecording: ServerRecordingController,
    private val appSettings: AppSettings,
    private val recordingController: RecordingController,
) {
    private companion object {
        const val POLL_INTERVAL_MS = 10_000L
    }

    // Main.immediate: stopStream() is @MainThread; the network call suspends
    // without blocking the main thread (Ktor CIO switches dispatchers itself).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // PROCESS-scoped on purpose (this controller is an app-scoped Koin `single`, started once in
    // ScreenStreamApp.onCreate): a poll run that begins while the phone cannot reach the server - the
    // state auto-reconnect now makes long-lived - must not adopt an operator Stop pressed during that
    // outage as its own baseline, and an isStreaming flap must not re-baseline either. See
    // RemoteStopMarkerTracker for the full reasoning and the residual cold-start gap.
    private val stopMarkers = RemoteStopMarkerTracker()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        XLog.d(getLog("start"))
        scope.launch {
            streamingModulesManager.activeModuleStateFlow
                .flatMapLatest { module -> module?.isStreaming ?: flowOf(false) }
                .distinctUntilChanged()
                .collectLatest { streaming ->
                    if (streaming) pollWhileStreaming()
                }
        }
    }

    // Runs only while the active module reports isStreaming == true; collectLatest
    // cancels this loop the moment streaming stops.
    private suspend fun pollWhileStreaming() {
        val settings = pairingSettings.data.value
        val token = settings.deviceToken
        val baseUrl = settings.serverBaseUrl
        if (token.isBlank()) {
            XLog.d(getLog("pollWhileStreaming", "Not paired; skipping"))
            return
        }

        // The marker memory is the process-scoped [stopMarkers] above, NOT a local: we act only on a
        // change versus the last value this device actually observed, and it is never re-baselined per
        // re-publication, so a remote Stop pressed while the phone is offline is still seen by the
        // first successful poll after connectivity returns.

        // A single 401 is not proof of revocation. The MediaMTX auth hook answers 500
        // when the Go server or Postgres is down and MediaMTX turns that into a 401 for
        // the client; a captive portal looks the same. Only two CONSECUTIVE 401s (>= 10 s
        // apart) end the session, so a transient outage cannot kill a reconnecting stream.
        // This controller is the ONLY authority on token revocation while streaming.
        var consecutiveInvalidToken = 0

        // The video source is locked while the capture runs (CaptureLock), so this is the value the module started with.
        val source = PublishReport.sourceAtStart(appSettings.loaded.value, appSettings.data.value.videoSource)
        var loggedReport: PublishReport? = null

        while (currentCoroutineContext().isActive) {
            val report = PublishReport(source, recordingController.state.value.isLocalRecording())
            if (report != loggedReport) {
                loggedReport = report
                XLog.i(getLog("pollWhileStreaming", "Report: ${report.describe()}"))
            }
            try {
                val marker = serverRecording.observe { pairingApi.pollState(baseUrl, token, report) }.stopRequestedAt
                consecutiveInvalidToken = 0
                // Records the marker before deciding, and on the acting path too: that is what keeps a
                // command which already stopped a session from stopping the next one.
                if (stopMarkers.onMarkerObserved(marker)) {
                    XLog.i(getLog("pollWhileStreaming", "Remote stop requested; stopping stream"))
                    streamingModulesManager.activeModuleStateFlow.value?.stopStream("remote")
                    return
                }
            } catch (error: PairingApiError.InvalidToken) {
                if (++consecutiveInvalidToken >= 2) {
                    XLog.i(getLog("pollWhileStreaming", "Token revoked (2 consecutive); stopping stream"))
                    streamingModulesManager.activeModuleStateFlow.value?.stopStream("remote-revoked")
                    return
                }
                XLog.i(getLog("pollWhileStreaming", "InvalidToken #1; retrying next tick"))
            } catch (error: Throwable) {
                // Network/transient error must NEVER stop the stream — retry next tick.
                XLog.d(getLog("pollWhileStreaming", "Poll failed (ignored): ${error.message}"))
            }
            delay(POLL_INTERVAL_MS)
        }
    }
}
