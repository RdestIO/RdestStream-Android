package info.dvkr.screenstream.common.stop

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** What one delivery attempt of a stop report came to. */
public enum class StopReportResult {
    /** The server took the report. */
    SENT,

    /** The server will never take it (revoked token, rejected body, a server without the endpoint). */
    DROP,

    /** Network or server trouble: try again later. */
    RETRY
}

/**
 * Sends the cause of an ended live session to the companion server, off the module's teardown thread.
 *
 * Only the newest report is kept: a later accepted stop cancels a pending one. A stop that arrives less than
 * [FIRST_STOP_WINS_MS] after the last accepted one is ignored, so a teardown that throws and re-enters
 * `stopStream` as `HandleMessageException` cannot turn e.g. `panel_stop` into `device_error`.
 * A report that keeps failing is retried after [BACKOFF_MS], then every [STEADY_BACKOFF_MS], until it is
 * older than [MAX_AGE_MS] (the server ignores older ones).
 *
 * The credentials are read once, when the stop is accepted: unpairing blanks the token right after.
 */
public class StopReportDispatcher(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val sleep: suspend (Long) -> Unit,
    private val credentials: () -> Pair<String, String>?,
    private val send: suspend (baseUrl: String, token: String, reason: String, elapsedMs: Long) -> StopReportResult
) : StreamStopListener {

    private companion object {
        private const val FIRST_STOP_WINS_MS = 2_000L
        private val BACKOFF_MS = longArrayOf(2_000L, 5_000L, 10_000L, 30_000L)
        private const val STEADY_BACKOFF_MS = 60_000L
        private const val MAX_AGE_MS = 600_000L
    }

    private val lock = Any()
    private var pending: Job? = null
    private var lastAcceptedAt: Long? = null

    override fun onSessionEnded(reason: String?, wasLive: Boolean) {
        if (!wasLive) return
        val cause = StopCauses.classify(reason)
        if (cause == StopCause.NOT_REPORTED) return
        val (baseUrl, token) = credentials() ?: return
        enqueue(cause, baseUrl, token, firstStopWins = true)
    }

    /** Reports [cause] now, replacing any pending report. Not subject to the first-stop-wins window. */
    public fun report(cause: StopCause, baseUrl: String, token: String) {
        enqueue(cause, baseUrl, token, firstStopWins = false)
    }

    private fun enqueue(cause: StopCause, baseUrl: String, token: String, firstStopWins: Boolean) {
        val wire = cause.wire ?: return
        val stoppedAt = clock()
        val job = synchronized(lock) {
            val last = lastAcceptedAt
            if (firstStopWins && last != null && stoppedAt - last < FIRST_STOP_WINS_MS) {
                XLog.d(getLog("enqueue", "Ignored $wire: ${stoppedAt - last} ms after the previous stop"))
                return
            }
            lastAcceptedAt = stoppedAt
            pending?.cancel()
            scope.launch(start = CoroutineStart.LAZY) { deliver(wire, baseUrl, token, stoppedAt) }
                .also { pending = it }
        }
        // Started outside the lock: an unconfined scope would otherwise run the first attempt while holding it.
        job.start()
    }

    private suspend fun deliver(wire: String, baseUrl: String, token: String, stoppedAt: Long) {
        var attempt = 0
        while (true) {
            val elapsedMs = clock() - stoppedAt
            if (elapsedMs > MAX_AGE_MS) {
                XLog.i(getLog("deliver", "Gave up on $wire after $attempt attempts"))
                return
            }
            val result = try {
                send(baseUrl, token, wire, elapsedMs)
            } catch (cause: CancellationException) {
                // Rethrows when this job was cancelled (a newer stop, the scope). Otherwise the exception is not
                // ours, e.g. a timeout leaking out of the HTTP client, and the attempt merely failed.
                currentCoroutineContext().ensureActive()
                XLog.w(getLog("deliver", "Send cancelled with the report still pending: ${cause.message}"), cause)
                StopReportResult.RETRY
            } catch (cause: Throwable) {
                XLog.w(getLog("deliver", "Send failed: ${cause.message}"), cause)
                StopReportResult.RETRY
            }
            when (result) {
                StopReportResult.SENT -> XLog.i(getLog("deliver", "Sent $wire, elapsed=$elapsedMs ms"))
                StopReportResult.DROP -> XLog.i(getLog("deliver", "Dropped $wire: rejected by the server"))
                StopReportResult.RETRY ->
                    XLog.i(getLog("deliver", "Attempt ${attempt + 1} for $wire failed, elapsed=$elapsedMs ms"))
            }
            if (result != StopReportResult.RETRY) return
            sleep(BACKOFF_MS.getOrElse(attempt++) { STEADY_BACKOFF_MS })
        }
    }
}
