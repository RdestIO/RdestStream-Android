package info.dvkr.screenstream.ui.tabs.preview

import info.dvkr.screenstream.auth.AuthorizedCalls
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.views.DeleteWarning
import info.dvkr.screenstream.viewer.views.EditorResult
import info.dvkr.screenstream.viewer.views.EditorTarget
import info.dvkr.screenstream.viewer.views.SharedViewSummary
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import info.dvkr.screenstream.viewer.views.ViewList
import info.dvkr.screenstream.viewer.views.ViewListState
import info.dvkr.screenstream.viewer.views.ViewRow
import info.dvkr.screenstream.viewer.views.ViewSharing
import info.dvkr.screenstream.viewer.views.ViewSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The views segment's rules: [ViewsList] on a hand-stepped thread, the server played by the test one answer at a time. */
class ViewsListTest {

    /**
     * Runs nothing until [runAll]: the test thread is the list's one thread. With [immediate], code that [runAll] runs resumes coroutines
     * in place, as `Main.immediate` does on the main thread: a session ending inside a call reaches the logout collector first.
     */
    private class StepDispatcher(private val immediate: Boolean = false) : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        private var running = false

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = !(immediate && running)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            var steps = 0
            while (queue.isNotEmpty()) {
                check(++steps < 10_000) { "the list does not settle" }
                running = true
                try {
                    queue.removeFirst().run()
                } finally {
                    running = false
                }
            }
        }
    }

    /** The session: hands out its server and token, and ends itself when the server refuses the token or the account, as AuthSession does. */
    private class FakeSession : AuthorizedCalls {
        val state = MutableStateFlow(true)
        override val loggedIn: Flow<Boolean> = state
        var calls = 0

        override suspend fun <T> authorized(block: suspend (serverBaseUrl: String, accessToken: String) -> T): T {
            calls++
            if (!state.value) throw ViewerApiError.Unauthorized()
            try {
                return block(SERVER, TOKEN)
            } catch (error: ViewerApiError.Unauthorized) {
                state.value = false
                throw error
            } catch (error: ViewerApiError.AccountBlocked) {
                state.value = false
                throw error
            }
        }
    }

    /** One call to the server, waiting for the test's answer. */
    private class Call<T>(val args: List<String>) {
        val answer = CompletableDeferred<T>()
    }

    private val dispatcher = StepDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val session = FakeSession()
    private val editor = ViewEditorRequest()
    private val reads = mutableListOf<Call<ViewList>>()
    private val sharings = mutableListOf<Call<ViewSharing>>()
    private val deletes = mutableListOf<Call<Unit>>()

    private val views = ViewsList(
        scope = scope,
        authorized = session,
        views = { server, token -> Call<ViewList>(listOf(server, token)).also { reads += it }.answer.await() },
        sharing = { server, token, id -> Call<ViewSharing>(listOf(server, token, id)).also { sharings += it }.answer.await() },
        delete = { server, token, id -> Call<Unit>(listOf(server, token, id)).also { deletes += it }.answer.await() },
        editor = editor
    )

    private val akcja = ViewSummary("v1", "Akcja Odra", 6)
    private val cwiczenia = ViewSummary("v2", "Ćwiczenia", 3)
    private val powodz = SharedViewSummary("v3", "Powódź", 9, "Jan K.")
    private val list = ViewList(listOf(akcja, cwiczenia), listOf(powodz))
    private val akcjaRow = ViewRow.Own("v1", "Akcja Odra", 6)
    private val cwiczeniaRow = ViewRow.Own("v2", "Ćwiczenia", 3)
    private val powodzRows = listOf(ViewRow.SharedHeader, ViewRow.Shared("v3", "Powódź", 9, "Jan K."))
    private val allRows = ViewListState.Rows(listOf(akcjaRow, cwiczeniaRow) + powodzRows, false)

    private val gone = ViewerApiError.Unexpected(404, "view_not_found")
    private val network = ViewerApiError.Network(IOException("reset"))

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() {
        scope.cancel()
        dispatcher.runAll()
    }

    private fun settle() = dispatcher.runAll()

    private fun <T> Call<T>.ok(value: T) {
        answer.complete(value)
        settle()
    }

    private fun <T> Call<T>.fail(error: Throwable) {
        answer.completeExceptionally(error)
        settle()
    }

    private fun shownWithRows() {
        settle()
        views.shown()
        settle()
        reads.last().ok(list)
        assertEquals(allRows, views.list.value)
    }

    private fun askDeleteOfAkcja(sharing: ViewSharing = ViewSharing(emptyList(), false)) {
        views.askDelete(akcjaRow)
        settle()
        sharings.last().ok(sharing)
    }

    @Test fun theListIsReadAtEachShowingAndNeverByItself() {
        settle()
        assertEquals(0, reads.size)
        assertEquals(ViewListState.Loading, views.list.value)
        views.shown()
        settle()
        assertEquals(1, reads.size)
        reads[0].ok(list)
        assertEquals(allRows, views.list.value)
        settle()
        assertEquals(1, reads.size)
        views.shown()
        settle()
        assertEquals(2, reads.size)
    }

    @Test fun everyCallGoesThroughTheSession() {
        shownWithRows()
        askDeleteOfAkcja()
        views.confirmDelete()
        settle()
        assertEquals(listOf(SERVER, TOKEN), reads[0].args)
        assertEquals(listOf(SERVER, TOKEN, "v1"), sharings[0].args)
        assertEquals(listOf(SERVER, TOKEN, "v1"), deletes[0].args)
        assertEquals(3, session.calls)
    }

    @Test fun aFirstReadThatFailsOffersARetryAndALaterOneKeepsTheRows() {
        settle()
        views.shown()
        settle()
        reads[0].fail(network)
        assertEquals(ViewListState.Failed, views.list.value)
        views.refresh()
        settle()
        assertTrue(views.refreshing.value)
        reads[1].ok(list)
        assertFalse(views.refreshing.value)
        assertEquals(allRows, views.list.value)
        views.refresh()
        settle()
        reads[2].fail(ViewerApiError.Unexpected(500, "internal_error"))
        assertEquals(allRows.copy(refreshFailed = true), views.list.value)
        assertFalse(views.refreshing.value)
    }

    @Test fun noViewsIsEmpty() {
        settle()
        views.shown()
        settle()
        reads[0].ok(ViewList(emptyList(), emptyList()))
        assertEquals(ViewListState.Empty, views.list.value)
    }

    @Test fun aNewerReadReplacesOneUnderWay() {
        settle()
        views.shown()
        settle()
        views.refresh()
        settle()
        assertEquals(2, reads.size)
        reads[0].ok(ViewList(listOf(cwiczenia), emptyList()))
        assertEquals(ViewListState.Loading, views.list.value)
        assertTrue(views.refreshing.value)
        reads[1].ok(list)
        assertEquals(allRows, views.list.value)
        assertFalse(views.refreshing.value)
    }

    @Test fun aShowingBeforeTheLoginIsKnownReadsOnceTheSessionIs() {
        session.state.value = false
        settle()
        views.shown()
        views.refresh()
        settle()
        assertEquals(0, reads.size)
        assertFalse(views.refreshing.value)
        session.state.value = true
        settle()
        assertEquals(1, reads.size)
    }

    @Test fun anEndedSessionEmptiesEverythingAndDropsWhatIsUnderWay() {
        shownWithRows()
        views.askDelete(akcjaRow)
        views.refresh()
        settle()
        session.state.value = false
        settle()
        assertEquals(ViewListState.Loading, views.list.value)
        assertNull(views.deleting.value)
        assertFalse(views.refreshing.value)
        reads.last().ok(list)
        sharings.last().ok(ViewSharing(emptyList(), false))
        assertEquals(ViewListState.Loading, views.list.value)
        assertNull(views.deleting.value)
    }

    @Test fun aRefusedTokenOrABlockedAccountEndsTheSessionWithoutAMessageHere() {
        listOf(ViewerApiError.Unauthorized(), ViewerApiError.AccountBlocked()).forEach { error ->
            session.state.value = true
            shownWithRows()
            views.refresh()
            settle()
            reads.last().fail(error)
            assertFalse(session.state.value)
            assertEquals(ViewListState.Loading, views.list.value, "$error")
            assertNull(views.message.value)
        }
    }

    @Test fun deleteAsksFirstAndWaitsForTheSharingItShows() {
        shownWithRows()
        views.askDelete(akcjaRow)
        settle()
        assertEquals(DeleteDialog("v1", "Akcja Odra", null), views.deleting.value)
        views.confirmDelete()
        settle()
        assertEquals(0, deletes.size)
        sharings[0].ok(ViewSharing(listOf("Zespół A", "Zespół B"), true))
        assertEquals(DeleteDialog("v1", "Akcja Odra", DeleteWarning(listOf("Zespół A", "Zespół B"), true, false)), views.deleting.value)
        views.confirmDelete()
        settle()
        assertEquals(1, deletes.size)
        assertNull(views.deleting.value)
    }

    @Test fun anUncheckedSharingStillAsksAndSaysSo() {
        shownWithRows()
        views.askDelete(akcjaRow)
        settle()
        sharings[0].fail(network)
        assertEquals(DeleteDialog("v1", "Akcja Odra", DeleteWarning(emptyList(), false, true)), views.deleting.value)
    }

    @Test fun aDoubleTapDeletesOnce() {
        shownWithRows()
        askDeleteOfAkcja()
        views.confirmDelete()
        views.confirmDelete()
        settle()
        views.askDelete(akcjaRow)
        views.askDelete(cwiczeniaRow)
        settle()
        assertNull(views.deleting.value)
        assertEquals(1, deletes.size)
        assertEquals(1, sharings.size)
    }

    @Test fun aDeleteUnderWayShowsOnItsRowAndBlocksTheOthersUntilItEnds() {
        shownWithRows()
        askDeleteOfAkcja()
        assertNull(views.deletingId.value)
        views.confirmDelete()
        settle()
        assertEquals("v1", views.deletingId.value)
        views.askDelete(cwiczeniaRow)
        views.askDelete(akcjaRow)
        settle()
        assertNull(views.deleting.value)
        assertEquals("v1", views.deletingId.value)
        assertEquals(1, sharings.size)
        deletes[0].ok(Unit)
        assertNull(views.deletingId.value)
        views.askDelete(cwiczeniaRow)
        settle()
        assertEquals(DeleteDialog("v2", "Ćwiczenia", null), views.deleting.value)
    }

    @Test fun aDeleteThatFailsOrIsDroppedLeavesItsRow() {
        shownWithRows()
        askDeleteOfAkcja()
        views.confirmDelete()
        settle()
        deletes[0].fail(network)
        assertNull(views.deletingId.value)
        askDeleteOfAkcja()
        views.confirmDelete()
        settle()
        assertEquals("v1", views.deletingId.value)
        session.state.value = false
        settle()
        assertNull(views.deletingId.value)
    }

    // On the main thread a session that ends inside a call reaches the logout collector before the call returns: the call's own result
    // must not land on the emptied list.
    @Test fun whatACallThatEndedTheSessionBringsBackIsDropped() {
        val dispatcher = StepDispatcher(immediate = true)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val session = FakeSession()
        val reads = mutableListOf<Call<ViewList>>()
        val sharings = mutableListOf<Call<ViewSharing>>()
        val deletes = mutableListOf<Call<Unit>>()
        val views = ViewsList(
            scope = scope,
            authorized = session,
            views = { server, token -> Call<ViewList>(listOf(server, token)).also { reads += it }.answer.await() },
            sharing = { server, token, id -> Call<ViewSharing>(listOf(server, token, id)).also { sharings += it }.answer.await() },
            delete = { server, token, id -> Call<Unit>(listOf(server, token, id)).also { deletes += it }.answer.await() },
            editor = ViewEditorRequest()
        )
        fun <T> Call<T>.give(value: T) {
            answer.complete(value)
            dispatcher.runAll()
        }
        fun <T> Call<T>.end(error: Throwable) {
            answer.completeExceptionally(error)
            dispatcher.runAll()
        }
        try {
            dispatcher.runAll()
            views.shown()
            dispatcher.runAll()
            reads[0].give(list)
            views.refresh()
            dispatcher.runAll()
            reads[1].end(ViewerApiError.Unauthorized())
            assertFalse(session.state.value)
            assertEquals(ViewListState.Loading, views.list.value)
            assertFalse(views.refreshing.value)

            session.state.value = true
            dispatcher.runAll()
            views.shown()
            dispatcher.runAll()
            reads[2].give(list)
            views.askDelete(akcjaRow)
            dispatcher.runAll()
            sharings[0].end(ViewerApiError.AccountBlocked())
            assertNull(views.deleting.value)

            session.state.value = true
            dispatcher.runAll()
            views.shown()
            dispatcher.runAll()
            reads[3].give(list)
            views.askDelete(akcjaRow)
            dispatcher.runAll()
            sharings[1].give(ViewSharing(emptyList(), false))
            views.confirmDelete()
            dispatcher.runAll()
            deletes[0].end(ViewerApiError.AccountBlocked())
            assertEquals(ViewListState.Loading, views.list.value)
            assertNull(views.deletingId.value)
            assertNull(views.message.value)
            assertEquals(4, reads.size)
        } finally {
            scope.cancel()
            dispatcher.runAll()
        }
    }

    @Test fun cancelChangesNothing() {
        shownWithRows()
        views.askDelete(akcjaRow)
        settle()
        views.dismissDelete()
        settle()
        assertNull(views.deleting.value)
        sharings[0].ok(ViewSharing(listOf("Zespół A"), false))
        assertNull(views.deleting.value)
        views.confirmDelete()
        settle()
        assertEquals(0, deletes.size)
        assertEquals(allRows, views.list.value)
        assertEquals(1, reads.size)
        assertNull(views.message.value)
    }

    @Test fun aDeletedViewLeavesTheListAtOnceAndTheListIsReadAgain() {
        shownWithRows()
        askDeleteOfAkcja()
        views.confirmDelete()
        settle()
        deletes[0].ok(Unit)
        assertEquals(ViewListState.Rows(listOf(cwiczeniaRow) + powodzRows, false), views.list.value)
        assertNull(views.message.value)
        assertEquals(2, reads.size)
        reads[1].fail(network)
        assertEquals(ViewListState.Rows(listOf(cwiczeniaRow) + powodzRows, true), views.list.value)
    }

    @Test fun theLastViewDeletedLeavesAnEmptyList() {
        settle()
        views.shown()
        settle()
        reads[0].ok(ViewList(listOf(akcja), emptyList()))
        askDeleteOfAkcja()
        views.confirmDelete()
        settle()
        deletes[0].ok(Unit)
        assertEquals(ViewListState.Empty, views.list.value)
    }

    @Test fun aReadUnderWayWhenADeleteSucceedsIsDropped() {
        shownWithRows()
        askDeleteOfAkcja()
        views.refresh()
        views.confirmDelete()
        settle()
        assertEquals(2, reads.size)
        deletes[0].ok(Unit)
        reads[1].ok(list)
        assertEquals(ViewListState.Rows(listOf(cwiczeniaRow) + powodzRows, false), views.list.value)
        assertTrue(views.refreshing.value)
        reads[2].ok(ViewList(listOf(cwiczenia), listOf(powodz)))
        assertEquals(ViewListState.Rows(listOf(cwiczeniaRow) + powodzRows, false), views.list.value)
        assertFalse(views.refreshing.value)
    }

    @Test fun aViewDeletedElsewhereSaysSoAndLeavesTheList() {
        shownWithRows()
        askDeleteOfAkcja()
        views.confirmDelete()
        settle()
        deletes[0].fail(gone)
        assertEquals(ViewsMessage.VIEW_GONE, views.message.value)
        assertEquals(ViewListState.Rows(listOf(cwiczeniaRow) + powodzRows, false), views.list.value)
        assertEquals(2, reads.size)
        views.dismissMessage()
        assertNull(views.message.value)
    }

    @Test fun theSharingOfAViewDeletedElsewhereSaysSoWithoutAsking() {
        shownWithRows()
        views.askDelete(akcjaRow)
        settle()
        sharings[0].fail(gone)
        assertNull(views.deleting.value)
        assertEquals(ViewsMessage.VIEW_GONE, views.message.value)
        assertEquals(ViewListState.Rows(listOf(cwiczeniaRow) + powodzRows, false), views.list.value)
        assertEquals(2, reads.size)
        assertEquals(0, deletes.size)
    }

    @Test fun aFailedDeleteSaysSoKeepsTheRowAndReadsAgain() {
        listOf(network, ViewerApiError.Unexpected(500, "internal_error"), ViewerApiError.Unexpected(429, "rate_limited")).forEach { error ->
            views.dismissMessage()
            shownWithRows()
            askDeleteOfAkcja()
            views.confirmDelete()
            settle()
            val readsBefore = reads.size
            deletes.last().fail(error)
            assertEquals(ViewsMessage.DELETE_FAILED, views.message.value, "$error")
            assertEquals(allRows, views.list.value)
            assertEquals(readsBefore + 1, reads.size)
        }
    }

    @Test fun aSessionThatEndsDuringADeleteShowsNoDeleteMessage() {
        shownWithRows()
        askDeleteOfAkcja()
        views.confirmDelete()
        settle()
        deletes[0].fail(ViewerApiError.AccountBlocked())
        assertFalse(session.state.value)
        assertNull(views.message.value)
        assertEquals(ViewListState.Loading, views.list.value)
    }

    @Test fun theEditorOpensForANewViewAndForAnOwnOne() {
        views.newView()
        assertEquals(EditorTarget.New, editor.target.value)
        editor.close()
        views.edit(akcjaRow)
        assertEquals(EditorTarget.Edit("v1", "Akcja Odra"), editor.target.value)
    }

    @Test fun whatTheEditorSavedIsReadAndAViewGoneMeanwhileSaysSo() {
        shownWithRows()
        views.edit(akcjaRow)
        editor.close(EditorResult.SAVED)
        settle()
        assertEquals(2, reads.size)
        assertNull(views.message.value)
        views.edit(akcjaRow)
        editor.close(EditorResult.VIEW_GONE)
        settle()
        assertEquals(3, reads.size)
        assertEquals(ViewsMessage.VIEW_GONE, views.message.value)
        views.edit(akcjaRow)
        editor.close()
        settle()
        assertEquals(3, reads.size)
    }

    @Test fun aGridWhoseViewWentAwaySaysSoAndTheListIsReadAgain() {
        shownWithRows()
        views.viewGone()
        settle()
        assertEquals(ViewsMessage.VIEW_GONE, views.message.value)
        assertEquals(2, reads.size)
    }

    @Test fun noViewContentOrTokenInTheLog() {
        val lines = TestLogger.capture {
            shownWithRows()
            views.refresh(); settle(); reads.last().fail(network)
            views.askDelete(akcjaRow); settle(); sharings.last().fail(network)
            views.confirmDelete(); settle(); deletes.last().fail(ViewerApiError.Unexpected(500, "internal_error"))
            views.askDelete(cwiczeniaRow); settle(); sharings.last().fail(gone)
            views.viewGone(); settle(); reads.last().fail(IllegalStateException("parse"))
            session.state.value = false; settle()
        }
        lines.forEach { line ->
            listOf(TOKEN, "Bearer", "v1", "v2", "v3", "Akcja", "Ćwiczenia", "Powódź", "Jan K.").forEach { assertFalse(it in line, "$it in: $line") }
        }
    }

    private companion object {
        const val SERVER = "https://s.example"
        const val TOKEN = "tok-3f9a"
    }
}
