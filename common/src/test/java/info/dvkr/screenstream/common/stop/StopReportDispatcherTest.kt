package info.dvkr.screenstream.common.stop

import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StopReportDispatcherTest {

    private data class Sent(val baseUrl: String, val token: String, val reason: String, val elapsedMs: Long)

    private companion object {
        const val BASE_URL = "https://stream.example"
        const val TOKEN = "device-token"
        const val MAX_AGE_MS = 600_000L
        val BACKOFF_MS = listOf(2_000L, 5_000L, 10_000L, 30_000L)
        const val STEADY_BACKOFF_MS = 60_000L
    }

    private var now = 0L
    private val sent = mutableListOf<Sent>()
    private lateinit var scope: CoroutineScope

    @BeforeTest
    fun setUp() {
        TestLogger.ensureInitialized()
        scope = CoroutineScope(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        // A job parked on a gated sleep would otherwise outlive the test.
        scope.cancel()
    }

    private fun dispatcher(
        credentials: () -> Pair<String, String>? = { BASE_URL to TOKEN },
        sleep: suspend (Long) -> Unit = { now += it },
        result: suspend (Sent) -> StopReportResult = { StopReportResult.SENT }
    ): StopReportDispatcher = StopReportDispatcher(
        scope = scope,
        clock = { now },
        sleep = sleep,
        credentials = credentials,
        send = { baseUrl, token, reason, elapsedMs ->
            val call = Sent(baseUrl, token, reason, elapsedMs)
            sent += call
            result(call)
        }
    )

    private fun reasons(): List<String> = sent.map { it.reason }

    @Test
    fun sendsClassifiedReasonWithElapsed() = runBlocking {
        dispatcher().onSessionEnded("User action: Button", true)

        assertEquals(listOf(Sent(BASE_URL, TOKEN, "device_stop", 0L)), sent)
    }

    @Test
    fun skipsNotLiveAndNotReported() = runBlocking {
        val dispatcher = dispatcher()
        dispatcher.onSessionEnded("User action: Button", false)
        dispatcher.onSessionEnded("OverlayServiceMicToggle", true)
        assertTrue(sent.isEmpty(), "nothing is sent for a stop that was not live or is not reported: $sent")

        // A skipped stop is not an accepted one: it opens no first-stop-wins window.
        dispatcher.onSessionEnded("remote", true)
        assertEquals(listOf("panel_stop"), reasons())
    }

    @Test
    fun skipsWhenUnpaired() = runBlocking {
        dispatcher(credentials = { null }).onSessionEnded("User action: Button", true)

        assertTrue(sent.isEmpty(), "nothing is sent without credentials: $sent")
    }

    @Test
    fun retriesWithBackoffThenGivesUp() = runBlocking {
        dispatcher(result = { StopReportResult.RETRY }).onSessionEnded("User action: Button", true)

        val expected = buildList {
            var elapsed = 0L
            var attempt = 0
            while (elapsed <= MAX_AGE_MS) {
                add(elapsed)
                elapsed += BACKOFF_MS.getOrElse(attempt++) { STEADY_BACKOFF_MS }
            }
        }
        assertEquals(listOf(0L, 2_000L, 7_000L, 17_000L, 47_000L, 107_000L), expected.take(6))
        assertEquals(expected, sent.map { it.elapsedMs })
        assertTrue(sent.last().elapsedMs <= MAX_AGE_MS)
        assertTrue(sent.all { it.reason == "device_stop" })
    }

    @Test
    fun dropsOnNotFound() = runBlocking {
        dispatcher(result = { StopReportResult.DROP }).onSessionEnded("User action: Button", true)

        assertEquals(1, sent.size)
    }

    @Test
    fun aThrowingSendIsRetried() = runBlocking {
        var calls = 0
        dispatcher(result = { if (calls++ == 0) throw IllegalStateException("boom") else StopReportResult.SENT })
            .onSessionEnded("User action: Button", true)

        assertEquals(listOf(0L, 2_000L), sent.map { it.elapsedMs })
    }

    @Test
    fun aForeignCancellationIsRetried() = runBlocking {
        // Not this job's cancellation (e.g. a timeout leaking out of the HTTP client): a failed attempt.
        var calls = 0
        dispatcher(result = { if (calls++ == 0) throw CancellationException("timeout") else StopReportResult.SENT })
            .onSessionEnded("User action: Button", true)

        assertEquals(listOf(0L, 2_000L), sent.map { it.elapsedMs })
    }

    @Test
    fun aReportCancelledDuringSendIsNotRetried() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val dispatcher = dispatcher(result = { if (it.reason == "device_stop") gate.await(); StopReportResult.SENT })

        dispatcher.onSessionEnded("User action: Button", true)
        // The newer stop cancels the pending job while its send is suspended: that cancellation ends it.
        now = 3_000
        dispatcher.onSessionEnded("remote", true)

        assertEquals(listOf("device_stop", "panel_stop"), reasons())
        assertEquals(listOf(0L, 0L), sent.map { it.elapsedMs })
    }

    @Test
    fun onSessionEndedReturnsWhileTheSendIsSuspended() {
        val executor = Executors.newSingleThreadExecutor()
        val ioScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val gate = CompletableDeferred<Unit>()
        val sendEntered = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val dispatcher = StopReportDispatcher(
            scope = ioScope,
            clock = { 0L },
            sleep = {},
            credentials = { BASE_URL to TOKEN },
            send = { _, _, _, _ ->
                sendEntered.countDown()
                gate.await()
                StopReportResult.SENT
            }
        )
        // The module's teardown thread.
        val caller = thread(name = "teardown") {
            dispatcher.onSessionEnded("User action: Button", true)
            returned.countDown()
        }
        try {
            assertTrue(returned.await(2, TimeUnit.SECONDS), "onSessionEnded waited for the send")
            assertTrue(sendEntered.await(5, TimeUnit.SECONDS), "the send never started")
        } finally {
            gate.complete(Unit)
            caller.join(5_000)
            ioScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun newerStopReplacesPending() = runBlocking {
        val ticks = Channel<Unit>(Channel.UNLIMITED)
        val dispatcher = dispatcher(sleep = { ticks.receive(); now += it }, result = { StopReportResult.RETRY })

        dispatcher.onSessionEnded("User action: Button", true)
        assertEquals(listOf("device_stop"), reasons())

        now = 3_000
        dispatcher.onSessionEnded("remote", true)
        repeat(3) { ticks.send(Unit) }

        assertEquals(listOf("device_stop", "panel_stop", "panel_stop", "panel_stop", "panel_stop"), reasons())
        assertEquals(listOf(0L, 0L, 2_000L, 7_000L, 17_000L), sent.map { it.elapsedMs })
    }

    @Test
    fun secondEndWithinTwoSecondsIsIgnored() = runBlocking {
        // The gated sleep leaves the clock to the test.
        val ticks = Channel<Unit>(Channel.UNLIMITED)
        val dispatcher = dispatcher(sleep = { ticks.receive() }, result = { StopReportResult.RETRY })

        dispatcher.onSessionEnded("remote", true)
        // A teardown that throws re-enters stopStream as HandleMessageException: the first stop wins.
        now = 1_999
        dispatcher.onSessionEnded("HandleMessageException", true)
        ticks.send(Unit)
        assertEquals(listOf("panel_stop", "panel_stop"), reasons())

        // The ignored event did not extend the window: 2 s after the accepted one, a stop replaces it.
        now = 2_000
        dispatcher.onSessionEnded("User action: Button", true)
        ticks.send(Unit)
        assertEquals(listOf("panel_stop", "panel_stop", "device_stop", "device_stop"), reasons())
        assertEquals(listOf(0L, 1_999L, 0L, 0L), sent.map { it.elapsedMs })
    }

    @Test
    fun explicitReportSuppressesTheModulesOwnStop() = runBlocking {
        val dispatcher = dispatcher()

        dispatcher.report(StopCause.DEVICE_STOP, BASE_URL, TOKEN)
        // Unpair reports first; the module's stop event can still see the token before it is cleared.
        now = 50
        dispatcher.onSessionEnded("PairingViewModel.unpair", true)

        assertEquals(listOf(Sent(BASE_URL, TOKEN, "device_stop", 0L)), sent)
    }

    /** The dispatcher logs, and XLog throws until it is initialized; [LogLevel.NONE] keeps printers out. */
    private object TestLogger {

        private var initialized = false

        fun ensureInitialized() {
            if (initialized) return
            initialized = true
            // A second init (another test class in the same JVM) only warns, so failures here are ignorable.
            runCatching { XLog.init(LogLevel.NONE) }
        }
    }
}
