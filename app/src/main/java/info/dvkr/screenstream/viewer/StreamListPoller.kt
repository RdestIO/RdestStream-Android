package info.dvkr.screenstream.viewer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

/**
 * The Preview tab's list: read every [REFRESH_INTERVAL] while the tab is visible and the user is logged in, and at once on [refresh].
 * A read keeps the rows on screen until its result is in. Hiding the tab cancels the reads, a pull included, and keeps the rows. Logging
 * out cancels the reads, drops a result still on its way and empties the list. [scope] runs on one thread, as `viewModelScope` does.
 */
internal class StreamListPoller(
    private val scope: CoroutineScope,
    loggedIn: Flow<Boolean>,
    private val fetch: suspend () -> List<StreamRow>,
    private val pause: suspend () -> Unit = { delay(REFRESH_INTERVAL) }
) {

    private val visible = MutableStateFlow(false)
    private val mutableState = MutableStateFlow<ListState>(ListState.Loading)
    private val mutableRefreshing = MutableStateFlow(false)
    private val reads = Mutex()
    private var shown = false
    private var signedIn = false
    private var session = 0
    private var refreshJob: Job? = null

    val state: StateFlow<ListState> = mutableState.asStateFlow()

    /** A [refresh] is under way. */
    val refreshing: StateFlow<Boolean> = mutableRefreshing.asStateFlow()

    init {
        scope.launch {
            combine(visible, loggedIn) { visible, loggedIn -> visible to loggedIn }.distinctUntilChanged().collectLatest { (visible, loggedIn) ->
                shown = visible
                signedIn = loggedIn
                if (!loggedIn) {
                    session++
                    refreshJob?.cancel()
                    mutableState.value = ListState.Loading
                } else if (!visible) {
                    refreshJob?.cancel()
                } else {
                    while (true) {
                        read()
                        pause()
                    }
                }
            }
        }
    }

    fun setVisible(visible: Boolean) {
        this.visible.value = visible
    }

    fun refresh() {
        if (!shown || !signedIn || refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            mutableRefreshing.value = true
            try {
                read()
            } finally {
                mutableRefreshing.value = false
            }
        }
    }

    private suspend fun read() = reads.withLock {
        val readFor = session
        val result = try {
            Result.success(fetch())
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            Result.failure(cause)
        }
        if (readFor == session) mutableState.value = ListState.next(mutableState.value, result)
    }

    companion object {
        val REFRESH_INTERVAL = 10.seconds
    }
}
