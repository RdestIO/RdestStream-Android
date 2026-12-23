package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepSignaling
import info.dvkr.screenstream.whep.WhepSignalingException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * One attempt's use of a [WhepSignaling]: [exchange] within [exchangeTimeoutMs], then [close] once, which cancels a
 * running [exchange] first and calls [WhepSignaling.close] off the caller's thread for at most [closeTimeoutMs]. The
 * close outlives the player's thread.
 */
internal class WhepSession(
    private val signaling: WhepSignaling,
    private val exchangeTimeoutMs: Long = EXCHANGE_TIMEOUT_MS,
    private val closeTimeoutMs: Long = CLOSE_TIMEOUT_MS
) {
    sealed interface Outcome {
        data class Answer(val sdp: String) : Outcome
        data class Refused(val status: Int?, val codecMismatch: Boolean, val reason: String) : Outcome
    }

    companion object {
        const val EXCHANGE_TIMEOUT_MS: Long = 20_000L
        const val CLOSE_TIMEOUT_MS: Long = 2_000L

        private val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
    }

    private val closed = AtomicBoolean(false)

    @Volatile
    private var running: Job? = null

    /** Throws [CancellationException] only when the caller is cancelled; every other failure is [Outcome.Refused]. */
    suspend fun exchange(offer: String): Outcome {
        if (closed.get()) return Outcome.Refused(null, false, "closed")
        return try {
            withTimeout(exchangeTimeoutMs) {
                withContext(Dispatchers.IO) {
                    running = coroutineContext[Job]
                    if (closed.get()) throw CancellationException("closed")
                    Outcome.Answer(signaling.exchange(offer))
                }
            }
        } catch (cause: TimeoutCancellationException) {
            Outcome.Refused(null, false, "no answer in $exchangeTimeoutMs ms")
        } catch (cause: WhepSignalingException) {
            Outcome.Refused(cause.status, cause.codecMismatch, "refused")
        } catch (cause: Throwable) {
            currentCoroutineContext().ensureActive()
            Outcome.Refused(null, false, if (closed.get()) "closed" else cause.javaClass.simpleName)
        } finally {
            running = null
        }
    }

    /** Any thread, once; null on a repeated call. */
    fun close(): Job? {
        if (!closed.compareAndSet(false, true)) return null
        val exchange = running
        exchange?.cancel()
        return closeScope.launch {
            withTimeoutOrNull(closeTimeoutMs) {
                exchange?.join()
                try {
                    signaling.close()
                } catch (cause: CancellationException) {
                    throw cause
                } catch (ignored: Throwable) {
                    Unit
                }
            }
        }
    }
}
