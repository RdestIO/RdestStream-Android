package info.dvkr.screenstream.pairing

import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.network.NetworkMonitor
import info.dvkr.screenstream.common.reconnect.NetworkState
import info.dvkr.screenstream.common.remote.PairingRefreshPolicy
import info.dvkr.screenstream.common.stop.StopCause
import info.dvkr.screenstream.remote.ServerRecordingController
import info.dvkr.screenstream.remote.StopReporter
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.webrtc.settings.WebRtcSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Stable
internal class PairingViewModel(
    private val pairingSettings: PairingSettings,
    private val rtspSettings: RtspSettings,
    private val webRtcSettings: WebRtcSettings,
    private val pairingApi: PairingApi,
    private val streamingModulesManager: StreamingModuleManager,
    private val networkMonitor: NetworkMonitor,
    private val stopReporter: StopReporter,
    private val serverRecording: ServerRecordingController
) : ViewModel() {

    internal sealed interface State {
        data object Unpaired : State
        data object Pairing : State

        @Immutable
        data class Paired(val streamName: String, val offline: Boolean) : State

        @Immutable
        data class Error(val error: PairingApiError) : State
    }

    private val writer = PairingWriter(pairingSettings, rtspSettings, webRtcSettings)

    private val pairingInProgress = MutableStateFlow(false)
    private val lastError = MutableStateFlow<PairingApiError?>(null)
    private val offline = MutableStateFlow(false)
    private var pairedThisSession = false
    private var lastRefreshAtMs: Long? = null

    internal val pairingSettingsData: StateFlow<PairingSettings.Data> = pairingSettings.data

    internal val state: StateFlow<State> =
        combine(pairingSettings.data, pairingInProgress, lastError, offline) { data, inProgress, error, offline ->
            when {
                data.deviceToken.isNotBlank() -> State.Paired(streamName = data.streamName, offline = offline)
                inProgress -> State.Pairing
                error != null -> State.Error(error)
                else -> State.Unpaired
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, State.Unpaired)

    init {
        viewModelScope.launch {
            // Wait for DataStore to load. If no token shows up shortly, there is nothing to refresh.
            val data = withTimeoutOrNull(3_000) { pairingSettings.data.first { it.deviceToken.isNotBlank() } } ?: return@launch
            if (pairedThisSession) return@launch
            refresh(data)
        }

        // The refresh above is one shot, so without this a single failure pinned "Offline, using saved
        // configuration" to the screen for the life of this view model - and pinned the cached publish
        // address with it. Ref-counted, so sharing the monitor with the streaming services is free; the
        // callback is unregistered in onCleared.
        networkMonitor.start()
        viewModelScope.launch {
            // The server's recording state is read once per network return, not again on AVAILABLE -> VALIDATED.
            var connected = networkMonitor.current.value.state.isConnected()
            networkMonitor.events.collect { event ->
                val nowConnected = event.snapshot.state.isConnected()
                if (nowConnected && connected.not()) serverRecording.refresh()
                connected = nowConnected
                when (event.snapshot.state) {
                    NetworkState.AVAILABLE, NetworkState.VALIDATED -> retryIfOffline("network ${event.snapshot.state}")
                    NetworkState.LOST, NetworkState.UNKNOWN -> Unit
                }
            }
        }
    }

    override fun onCleared() {
        networkMonitor.stop()
        super.onCleared()
    }

    /**
     * Called when the screen comes back to the foreground. Covers what the network events cannot: an
     * outage that produced no default-network transition at all (the server was down, not the link),
     * and the moment a user who saw the banner comes back to look at it.
     */
    internal fun onAppForegrounded() {
        serverRecording.refresh()
        viewModelScope.launch { retryIfOffline("foreground") }
    }

    private suspend fun retryIfOffline(reason: String) {
        val data = pairingSettings.data.value
        if (data.deviceToken.isBlank()) return
        if (PairingRefreshPolicy.shouldRetry(offline.value, SystemClock.elapsedRealtime(), lastRefreshAtMs).not()) return
        XLog.i(this@PairingViewModel.getLog("retryIfOffline", reason))
        refresh(data)
    }

    internal fun pair(serverBaseUrl: String, pin: String, deviceName: String) {
        if (pairingInProgress.value) return
        pairingInProgress.value = true
        lastError.value = null

        viewModelScope.launch {
            val baseUrl = serverBaseUrl.trim()
            try {
                val response = writer.pair(baseUrl) {
                    pairingApi.pair(baseUrl = baseUrl, pin = pin, deviceName = deviceName).also {
                        // Before the write: the start-up refresh in init must not run on the token the write stores.
                        pairedThisSession = true
                    }
                }
                XLog.i(this@PairingViewModel.getLog("pair", "Paired to stream: ${response.stream.name}"))
                offline.value = false
            } catch (error: PairingApiError) {
                XLog.w(this@PairingViewModel.getLog("pair", "Failed: ${error.message}"), error)
                lastError.value = error
            } finally {
                pairingInProgress.value = false
            }
        }
    }

    internal fun unpair() {
        viewModelScope.launch {
            XLog.i(this@PairingViewModel.getLog("unpair"))
            val module = streamingModulesManager.activeModuleStateFlow.value
            // Reported while the token is still set. The module's own stop event follows: it finds the token
            // cleared, or lands in the dispatcher's first-stop-wins window - either way it is not sent again.
            if (module?.isStreaming?.first() == true) stopReporter.reportNow(StopCause.DEVICE_STOP)
            module?.stopStream("PairingViewModel.unpair")
            clearPairing()
        }
    }

    internal fun clearError() {
        lastError.value = null
    }

    private suspend fun refresh(data: PairingSettings.Data) {
        XLog.d(this@PairingViewModel.getLog("refresh"))
        lastRefreshAtMs = SystemClock.elapsedRealtime()
        try {
            val stream = pairingApi.getConfig(baseUrl = data.serverBaseUrl, token = data.deviceToken)
            offline.value = false
            if (!writer.refresh(stream)) XLog.e(this@PairingViewModel.getLog("refresh", "Configuration not stored: a settings key cannot be used now"))
        } catch (error: PairingApiError) {
            when (error) {
                is PairingApiError.InvalidToken -> {
                    // A 401 is NOT proof of revocation: the MediaMTX auth hook returns 500 when
                    // the Go server or Postgres is down and the client sees 401. Auto-unpairing
                    // during a live session would reset serverAddress to "rtsp://", drop the UI
                    // back to the PIN screen (no Stop button) and stop the overlay button, leaving
                    // the reconnect loop running headless. While streaming we therefore treat it
                    // exactly like Network: keep the cached config and go offline. RemoteStopController
                    // (two consecutive InvalidToken) is the only authority on revocation.
                    val streamingNow =
                        streamingModulesManager.activeModuleStateFlow.value?.isStreaming?.first() == true
                    if (streamingNow) {
                        XLog.i(this@PairingViewModel.getLog("refresh", "InvalidToken while streaming: keeping cached config, deferring unpair"))
                        offline.value = true
                    } else {
                        XLog.i(this@PairingViewModel.getLog("refresh", "Token revoked. Auto-unpair"))
                        clearPairing()
                        lastError.value = error
                    }
                }

                is PairingApiError.Network -> {
                    XLog.i(this@PairingViewModel.getLog("refresh", "Server unreachable. Using cached config"), error)
                    offline.value = true
                }

                else -> {
                    XLog.w(this@PairingViewModel.getLog("refresh", "Failed: ${error.message}"), error)
                    offline.value = true
                }
            }
        }
    }

    private suspend fun clearPairing() {
        if (!writer.clear()) XLog.e(getLog("clearPairing", "Not fully cleared: a settings key cannot be used now"))
        offline.value = false
        lastError.value = null
    }
}

private fun NetworkState.isConnected(): Boolean = this == NetworkState.AVAILABLE || this == NetworkState.VALIDATED
