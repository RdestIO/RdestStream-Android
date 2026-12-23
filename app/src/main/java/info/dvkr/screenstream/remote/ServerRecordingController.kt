package info.dvkr.screenstream.remote

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.pairing.DeviceStateResponse
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.pairing.ServerRecordingResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reads and changes the paired stream's recording on the server for the switch on the paired card.
 *
 * Outside a stream `GET /devices/me/state` is read singly: through [refresh] (the Stream tab coming to the foreground,
 * the network coming back) and after a pairing change. While streaming, [RemoteStopController]'s poll feeds the switch
 * through [observe]. Read errors, 401 included, are only logged and never unpair.
 *
 * Every step of the switch also goes through [ServerRecordingChange], which publishes a change made elsewhere to
 * [changes]. It is decided here, on the step itself: a collector of [state] may miss the pending step of this phone's
 * own write, and would then take the write for a change made elsewhere.
 *
 * App-scoped singleton, started once in ScreenStreamApp.onCreate.
 */
internal class ServerRecordingController(
    private val pairingSettings: PairingSettings,
    private val pairingApi: PairingApi,
    private val streamingModulesManager: StreamingModuleManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutex = Mutex()
    private val switch = ServerRecordingSwitch()
    private val stateFlow = MutableStateFlow(switch.state)
    private val readsInFlight = AtomicInteger(0)
    private val streaming = MutableStateFlow(false)
    private val changesFlow =
        MutableSharedFlow<ServerRecordingChange.Notify>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val state: StateFlow<ServerRecordingState> = stateFlow.asStateFlow()

    /** Changes of the server's value made elsewhere (the web panel) and seen by a read during a stream. */
    val changes: SharedFlow<ServerRecordingChange.Notify> = changesFlow.asSharedFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        XLog.d(getLog("start"))
        streamingModulesManager.activeModuleStateFlow
            .flatMapLatest { module -> module?.isStreaming ?: flowOf(false) }
            .onEach { streaming.value = it }
            .catch { XLog.e(this@ServerRecordingController.getLog("streaming.catch: ${it.message}"), it) }
            .launchIn(scope)
        scope.launch {
            pairingSettings.loaded.first { it }
            // The value on disk is skipped: the process also starts in the background (WorkManager, boot autostart)
            // with no screen, and the Stream tab reads on its own when it comes to the foreground.
            pairingSettings.data
                .map { it.serverBaseUrl to it.deviceToken }
                .distinctUntilChanged()
                .drop(1)
                .collect { (_, token) ->
                    update { it.reset() }
                    // A read begun under the old pairing may still be in flight: reset() drops its answer, so it must
                    // not hold this one back.
                    if (token.isNotBlank()) read(skipWhileReading = false)
                }
        }
    }

    fun refresh() {
        read(skipWhileReading = true)
    }

    private fun read(skipWhileReading: Boolean) {
        scope.launch {
            // After a cold start ON_RESUME comes before DataStore has loaded, while the token still looks blank.
            pairingSettings.loaded.first { it }
            val data = pairingSettings.data.value
            // Checked and then counted by observe() with no suspension in between: everything here runs on main.
            if (data.deviceToken.isBlank() || (skipWhileReading && readsInFlight.get() > 0)) return@launch
            try {
                observe { pairingApi.getState(data.serverBaseUrl, data.deviceToken) }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                XLog.i(this@ServerRecordingController.getLog("read", "Read failed (ignored): ${cause.message}"))
            }
        }
    }

    /** Runs [read] and applies its `record_enabled` to the switch. Exceptions from [read] reach the caller unchanged. */
    suspend fun observe(read: suspend () -> DeviceStateResponse): DeviceStateResponse {
        readsInFlight.incrementAndGet()
        try {
            val readId = update { it.beginRead() }
            val response = read()
            update { it.onRead(readId, response.recordEnabled) }
            return response
        } finally {
            readsInFlight.decrementAndGet()
        }
    }

    fun setEnabled(enabled: Boolean) {
        scope.launch {
            if (update { it.beginWrite() }.not()) return@launch
            val data = pairingSettings.data.value
            // Anything but cancellation ends the write: an escaped exception would crash the app and leave it pending.
            val outcome = try {
                Result.success(pairingApi.setServerRecording(data.serverBaseUrl, data.deviceToken, enabled))
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                XLog.w(this@ServerRecordingController.getLog("setEnabled", "Failed: ${cause.message}"), cause)
                Result.failure(cause)
            }
            if (outcome.getOrNull() == ServerRecordingResult.NotSupported) {
                XLog.i(this@ServerRecordingController.getLog("setEnabled", "Not supported by the server"))
            }
            update { it.onWriteFinished(outcome) }
        }
    }

    fun clearFailure() {
        scope.launch { update { it.clearFailure() } }
    }

    private suspend inline fun <T> update(block: (ServerRecordingSwitch) -> T): T = mutex.withLock {
        val before = switch.state
        block(switch).also {
            stateFlow.value = switch.state
            ServerRecordingChange.of(before, switch.state, streaming.value)?.let { change ->
                XLog.i(getLog("update", "Changed elsewhere: $change"))
                changesFlow.tryEmit(change)
            }
        }
    }
}
