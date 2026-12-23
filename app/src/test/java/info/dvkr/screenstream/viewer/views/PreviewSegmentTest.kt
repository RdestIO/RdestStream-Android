package info.dvkr.screenstream.viewer.views

import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.viewer.ListState
import info.dvkr.screenstream.viewer.StreamListPoller
import info.dvkr.screenstream.viewer.StreamRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreviewSegmentTest {

    @Test fun theStreamListPollsOnlyWhenItIsShown() {
        assertTrue(PreviewSegment.listPolls(true, PreviewSegment.STREAMS))
        assertFalse(PreviewSegment.listPolls(true, PreviewSegment.VIEWS))
        assertFalse(PreviewSegment.listPolls(false, PreviewSegment.STREAMS))
        assertFalse(PreviewSegment.listPolls(false, PreviewSegment.VIEWS))
    }

    @Test fun theChoiceIsStoredUnderItsOwnKey() {
        assertEquals("PREVIEW_VIEWS_SELECTED", AppSettings.Key.PREVIEW_VIEWS_SELECTED.name)
        assertFalse(AppSettings.Data().previewViewsSelected)
        assertFalse(AppSettings.Default.PREVIEW_VIEWS_SELECTED)
        assertEquals(PreviewSegment.VIEWS, PreviewSegment.of(true))
        assertEquals(PreviewSegment.STREAMS, PreviewSegment.of(false))
    }

    /** Runs nothing until [runAll]: the test thread is the poller's one thread. */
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

    private val dispatcher = StepDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val answers = Channel<List<StreamRow>>()
    private val ticks = Channel<Unit>()
    private var reads = 0
    private val poller = StreamListPoller(scope, MutableStateFlow(true), fetch = { reads++; answers.receive() }, pause = { ticks.receive() })
    private val tabShown = MutableStateFlow(false)
    private val segment = MutableStateFlow<PreviewSegment?>(null)
    private val rows = listOf(StreamRow("1", "Dron 2", "Alfa", true, null, false))

    init {
        scope.launch { PreviewSegment.listPolls(tabShown, segment).collect(poller::setVisible) }
    }

    @AfterTest fun tearDown() {
        scope.cancel()
        dispatcher.runAll()
    }

    private fun settle() = dispatcher.runAll()
    private fun answer(): Boolean = answers.trySend(rows).isSuccess.also { settle() }
    private fun tick(): Boolean = ticks.trySend(Unit).isSuccess.also { settle() }

    // The Preview tab's wiring: the stream list of 1.12.1 behind the segment.
    @Test fun theStreamListIsNotReadBehindTheViewsSegmentAndKeepsItsRows() {
        tabShown.value = true
        settle()
        assertEquals(0, reads)

        segment.value = PreviewSegment.STREAMS
        settle()
        assertEquals(1, reads)
        assertTrue(answer())

        segment.value = PreviewSegment.VIEWS
        settle()
        assertFalse(tick()); assertEquals(1, reads)
        assertEquals(ListState.Rows(rows, false), poller.state.value)

        segment.value = PreviewSegment.STREAMS
        settle()
        assertEquals(2, reads)
        assertTrue(answer()); assertTrue(tick()); assertEquals(3, reads)

        tabShown.value = false
        settle()
        assertFalse(answer()); assertFalse(tick()); assertEquals(3, reads)
    }
}
