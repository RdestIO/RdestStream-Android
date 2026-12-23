package info.dvkr.screenstream.ui.tabs.preview

import info.dvkr.screenstream.auth.AuthorizedCalls
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.grid.SinglePreview
import info.dvkr.screenstream.viewer.grid.ViewGridController
import info.dvkr.screenstream.viewer.views.ViewDetail
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import info.dvkr.screenstream.viewer.views.ViewList
import info.dvkr.screenstream.viewer.views.ViewRow
import info.dvkr.screenstream.viewer.views.ViewSharing
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The views list's way into the grid: [ViewsGridHook] between a real [ViewsList] and a real [ViewGridController], on one hand-stepped thread. */
class ViewsGridHookTest {

    private class StepDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            var steps = 0
            while (queue.isNotEmpty()) {
                check(++steps < 10_000) { "nothing settles" }
                queue.removeFirst().run()
            }
        }
    }

    private class FakeSession : AuthorizedCalls {
        override val loggedIn: Flow<Boolean> = MutableStateFlow(true)

        override suspend fun <T> authorized(block: suspend (serverBaseUrl: String, accessToken: String) -> T): T = block("https://s.example", "tok")
    }

    private val dispatcher = StepDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var listReads = 0
    private var readAnswer: suspend (String) -> ViewDetail = { ViewDetail(it, "Akcja") }

    private val grid = ViewGridController(
        readView = { readAnswer(it) },
        playback = { error("no tile plays here") },
        thumbnail = { null },
        loggedIn = MutableStateFlow(true),
        singlePreview = MutableStateFlow(SinglePreview(null, false)),
        openSingle = { false },
        singleSound = MutableStateFlow(false),
        muteSingle = {},
        newPlayer = { error("no player here") },
        dispatcher = dispatcher,
        clock = { 0L },
        delay = { awaitCancellation() }
    )

    private val views = ViewsList(
        scope = scope,
        authorized = FakeSession(),
        views = { _, _ ->
            listReads++
            ViewList(emptyList(), emptyList())
        },
        sharing = { _, _, _ -> ViewSharing(emptyList(), false) },
        delete = { _, _, _ -> },
        editor = ViewEditorRequest()
    )

    private val hook = ViewsGridHook(scope, grid, views::viewGone)

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() {
        grid.close()
        scope.cancel()
        settle()
    }

    private fun settle() = dispatcher.runAll()

    @Test fun aRowOpensItsViewInTheGrid() {
        settle()
        hook.open(ViewRow.SharedHeader, 4)
        settle()
        assertNull(grid.state.value)

        hook.open(ViewRow.Own("v1", "Akcja", 6), 4)
        settle()
        val own = assertNotNull(grid.state.value)
        assertEquals(Triple("v1", "Akcja", 4), Triple(own.viewId, own.name, own.perPage))

        hook.open(ViewRow.Shared("v3", "Powódź", 9, "Jan K."), 9)
        settle()
        val shared = assertNotNull(grid.state.value)
        assertEquals(Triple("v3", "Powódź", 9), Triple(shared.viewId, shared.name, shared.perPage))
    }

    @Test fun aGoneViewShowsOnTheList() {
        settle()
        readAnswer = { throw ViewerApiError.Unexpected(404, "view_not_found") }
        hook.open(ViewRow.Own("v1", "Akcja", 6), 4)
        grid.setForeground(true)
        settle()

        assertNull(grid.state.value)
        assertEquals(ViewsMessage.VIEW_GONE, views.message.value)
        assertEquals(1, listReads)
        assertFalse(grid.viewGone.value)
    }
}
