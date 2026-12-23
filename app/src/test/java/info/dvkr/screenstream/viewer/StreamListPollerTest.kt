package info.dvkr.screenstream.viewer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class StreamListPollerTest {

    /** Runs nothing until [runAll]: the test thread is the poller's one thread, and every step is taken by hand. */
    private class StepDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            var steps = 0
            while (queue.isNotEmpty()) {
                check(++steps < 10_000) { "the poller does not settle" }
                queue.removeFirst().run()
            }
        }
    }

    // The test plays the server through [answers] and the 10 s pause through [ticks]. Both are rendezvous channels, so a send succeeds only
    // while the poller is waiting on that channel.
    private val dispatcher = StepDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val loggedIn = MutableStateFlow(true)
    private val answers = Channel<Result<List<StreamRow>>>()
    private val ticks = Channel<Unit>()
    private var reads = 0
    private val list = StreamListPoller(scope, loggedIn, fetch = { reads++; answers.receive().getOrThrow() }, pause = { ticks.receive() })

    private val rows = listOf(StreamRow("1", "Dron 2", "Alfa", true, null, false))
    private val rows2 = listOf(StreamRow("2", "Kamera", "Alfa", false, StopReasonText.DEVICE_STOP, true))

    @AfterTest fun tearDown() {
        scope.cancel()
        dispatcher.runAll()
    }

    private fun settle() = dispatcher.runAll()

    /** True when the poller was waiting for the answer and took it. */
    private fun answer(result: Result<List<StreamRow>>): Boolean = answers.trySend(result).isSuccess.also { settle() }

    /** True when the poller was in its pause and the pause ended. */
    private fun tick(): Boolean = ticks.trySend(Unit).isSuccess.also { settle() }

    private fun show(visible: Boolean) {
        list.setVisible(visible)
        settle()
    }

    private fun logIn(value: Boolean) {
        loggedIn.value = value
        settle()
    }

    private fun refresh() {
        list.refresh()
        settle()
    }

    private fun showFirstRows() {
        settle()
        show(true)
        assertTrue(answer(Result.success(rows)))
        assertEquals(ListState.Rows(rows, false), list.state.value)
    }

    @Test fun nothingIsReadUntilTheTabIsShown() {
        settle()
        assertFalse(answer(Result.success(rows))); assertFalse(tick()); assertEquals(0, reads); assertEquals(ListState.Loading, list.state.value)
        showFirstRows()
        assertEquals(1, reads)
    }

    @Test fun whileShownTheListIsReadAgainAfterEachPauseAndKeepsItsRowsMeanwhile() {
        assertEquals(10.seconds, StreamListPoller.REFRESH_INTERVAL)
        showFirstRows()
        assertFalse(answer(Result.success(rows2)))
        assertTrue(tick()); assertEquals(2, reads)
        assertEquals(ListState.Rows(rows, false), list.state.value)
        assertTrue(answer(Result.success(rows2))); assertEquals(ListState.Rows(rows2, false), list.state.value)
    }

    @Test fun hidingTheTabStopsTheReadsAndKeepsTheRows() {
        showFirstRows()
        show(false)
        assertFalse(tick()); assertEquals(1, reads); assertEquals(ListState.Rows(rows, false), list.state.value)
        show(true)
        assertEquals(2, reads)
        assertTrue(answer(Result.success(rows2))); assertEquals(ListState.Rows(rows2, false), list.state.value)
    }

    @Test fun hidingTheTabCancelsAPullUnderWayAndAPullWhileHiddenReadsNothing() {
        showFirstRows()
        refresh()
        assertTrue(list.refreshing.value); assertEquals(2, reads)
        show(false)
        assertFalse(list.refreshing.value); assertFalse(answer(Result.success(rows2))); assertEquals(ListState.Rows(rows, false), list.state.value)
        refresh()
        assertFalse(list.refreshing.value); assertEquals(2, reads)
    }

    @Test fun loggingOutStopsTheReadsAndEmptiesTheList() {
        showFirstRows()
        logIn(false)
        assertEquals(ListState.Loading, list.state.value)
        assertFalse(tick())
        refresh()
        assertFalse(answer(Result.success(rows))); assertEquals(1, reads); assertFalse(list.refreshing.value)
    }

    @Test fun aReadUnderWayWhenLoggingOutIsDropped() {
        settle()
        show(true)
        assertEquals(1, reads)
        logIn(false)
        assertFalse(answer(Result.success(rows))); assertEquals(ListState.Loading, list.state.value)
        logIn(true)
        assertEquals(2, reads)
        assertTrue(answer(Result.success(rows2))); assertEquals(ListState.Rows(rows2, false), list.state.value)
    }

    @Test fun aRefreshUnderWayWhenLoggingOutIsDropped() {
        showFirstRows()
        refresh()
        assertTrue(list.refreshing.value); assertEquals(2, reads)
        logIn(false)
        assertFalse(list.refreshing.value); assertFalse(answer(Result.success(rows2))); assertEquals(ListState.Loading, list.state.value)
    }

    @Test fun aRefreshKeepsTheRowsOnScreenAndAFailedOneMarksThem() {
        showFirstRows()
        refresh()
        assertTrue(list.refreshing.value); assertEquals(ListState.Rows(rows, false), list.state.value)
        assertTrue(answer(Result.failure(IOException())))
        assertFalse(list.refreshing.value); assertEquals(ListState.Rows(rows, true), list.state.value)
        refresh()
        assertTrue(answer(Result.success(rows2)))
        assertFalse(list.refreshing.value); assertEquals(ListState.Rows(rows2, false), list.state.value)
    }

    @Test fun aFirstReadThatFailsIsAnErrorTheNextReadCanEnd() {
        settle()
        show(true)
        assertTrue(answer(Result.failure(IOException()))); assertEquals(ListState.Failed, list.state.value)
        refresh()
        assertTrue(answer(Result.success(emptyList()))); assertEquals(ListState.Empty, list.state.value)
    }
}
