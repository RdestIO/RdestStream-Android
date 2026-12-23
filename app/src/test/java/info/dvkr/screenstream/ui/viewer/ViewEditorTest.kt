package info.dvkr.screenstream.ui.viewer

import info.dvkr.screenstream.R
import info.dvkr.screenstream.auth.AuthorizedCalls
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.viewer.StopReasonText
import info.dvkr.screenstream.viewer.StreamFilter
import info.dvkr.screenstream.viewer.StreamRow
import info.dvkr.screenstream.viewer.TeamChoice
import info.dvkr.screenstream.viewer.TeamRef
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.ViewerStream
import info.dvkr.screenstream.viewer.views.EditorResult
import info.dvkr.screenstream.viewer.views.EditorTarget
import info.dvkr.screenstream.viewer.views.Recipients
import info.dvkr.screenstream.viewer.views.SavePlan
import info.dvkr.screenstream.viewer.views.ViewDetail
import info.dvkr.screenstream.viewer.views.ViewDraft
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import info.dvkr.screenstream.viewer.views.ViewFailure
import info.dvkr.screenstream.viewer.views.ViewSharing
import info.dvkr.screenstream.viewer.views.ViewStreamEntry
import info.dvkr.screenstream.viewer.views.ViewSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The view editor's rules: [ViewEditor] on a hand-stepped thread, the server played by the test one answer at a time. */
class ViewEditorTest {

    /**
     * Runs nothing until [runAll]: the test thread is the editor's one thread. With [immediate], code that [runAll] runs resumes
     * coroutines in place, as `Main.immediate` does on the main thread: a session ending inside a call reaches the collectors first.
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
                check(++steps < 10_000) { "the editor does not settle" }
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
    private class Call<T>(val args: List<Any?>) {
        val answer = CompletableDeferred<T>()
    }

    private val dispatcher = StepDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val session = FakeSession()
    private val request = ViewEditorRequest()
    private val results = mutableListOf<EditorResult>()
    private val streamCalls = mutableListOf<Call<List<ViewerStream>>>()
    private val viewCalls = mutableListOf<Call<ViewDetail>>()
    private val sharingCalls = mutableListOf<Call<ViewSharing>>()
    private val createCalls = mutableListOf<Call<ViewSummary>>()
    private val updateCalls = mutableListOf<Call<ViewSummary>>()

    private val editor = newEditor(scope, session, request)

    private fun newEditor(scope: CoroutineScope, session: FakeSession, request: ViewEditorRequest) = ViewEditor(
        scope = scope,
        authorized = session,
        streams = { s, t -> Call<List<ViewerStream>>(listOf(s, t)).also { streamCalls += it }.answer.await() },
        view = { s, t, id -> Call<ViewDetail>(listOf(s, t, id)).also { viewCalls += it }.answer.await() },
        sharing = { s, t, id -> Call<ViewSharing>(listOf(s, t, id)).also { sharingCalls += it }.answer.await() },
        create = { s, t, name, ids -> Call<ViewSummary>(listOf(s, t, name, ids)).also { createCalls += it }.answer.await() },
        update = { s, t, id, name, ids -> Call<ViewSummary>(listOf(s, t, id, name, ids)).also { updateCalls += it }.answer.await() },
        pairing = { PairingSettings.Data() },
        request = request,
        locale = { Locale.ROOT }
    )

    private val dronA = ViewerStream("a", "Dron A", "pa", "device", true, null, null)
    private val dronB = ViewerStream("b", "Dron B", "pb", "device", false, "device_stop", null)
    private val dronC = ViewerStream("c", "Dron C", "pc", "device", true, null, null)
    private val streams = listOf(dronA, dronB, dronC)
    private val rows = listOf(
        StreamRow("a", "Dron A", null, true, null, false),
        StreamRow("c", "Dron C", null, true, null, false),
        StreamRow("b", "Dron B", null, false, StopReasonText.DEVICE_STOP, false)
    )
    private val detail = ViewDetail(
        id = "v1",
        name = "Akcja",
        editable = true,
        streams = listOf(
            ViewStreamEntry("a", "Dron A", accessible = true),
            ViewStreamEntry("x", "Dron X", accessible = false),
            ViewStreamEntry("b", "Dron B", accessible = true)
        )
    )
    private val privateView = ViewSharing(emptyList(), false)
    private val summary = ViewSummary("v1", "Akcja", 2)

    private val gone = ViewerApiError.Unexpected(404, "view_not_found")
    private val network = ViewerApiError.Network(IOException("reset"))

    @BeforeTest fun setUp() {
        TestLogger.ensureInitialized()
        scope.launch { request.results.collect { results += it } }
    }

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

    private val ready: EditorState.Ready get() = assertIs<EditorState.Ready>(editor.state.value)

    private fun openNew() {
        settle()
        request.open(EditorTarget.New)
        settle()
        streamCalls.last().ok(streams)
    }

    private fun openEdit(sharing: ViewSharing = privateView) {
        settle()
        request.open(EditorTarget.Edit("v1", "Akcja"))
        settle()
        streamCalls.last().ok(streams)
        viewCalls.last().ok(detail)
        sharingCalls.last().ok(sharing)
    }

    @Test fun aNewViewStartsEmptyWithTheUsersStreams() {
        settle()
        assertEquals(EditorState.Loading, editor.state.value)
        request.open(EditorTarget.New)
        settle()
        assertEquals(EditorState.Loading, editor.state.value)
        streamCalls[0].ok(streams)
        assertEquals(EditorState.Ready(ViewDraft("", emptyList(), null), rows, mapOf("a" to "Dron A", "b" to "Dron B", "c" to "Dron C")), editor.state.value)
        assertEquals(0, viewCalls.size + sharingCalls.size)
    }

    @Test fun aViewIsReadWithItsSharing() {
        openEdit(ViewSharing(listOf("Zespół A"), true))
        assertEquals(listOf<Any?>(SERVER, TOKEN, "v1"), viewCalls[0].args)
        assertEquals(listOf<Any?>(SERVER, TOKEN, "v1"), sharingCalls[0].args)
        assertEquals(ViewDraft.of(detail, ViewSharing(listOf("Zespół A"), true)), ready.draft)
        assertEquals("Dron X", ready.names["x"])
        assertEquals(rows, ready.rows)
    }

    @Test fun anUnreadableSharingIsUnknown() {
        settle()
        request.open(EditorTarget.Edit("v1", "Akcja"))
        settle()
        streamCalls[0].ok(streams)
        viewCalls[0].ok(detail)
        sharingCalls[0].fail(network)
        assertNull(ready.draft.original?.sharing)
        editor.move(1, 0)
        editor.save()
        settle()
        assertEquals(Recipients.Unknown, ready.confirm?.recipients)
    }

    @Test fun aStreamOfTheViewMissingFromTheUsersListIsOutOfReach() {
        settle()
        request.open(EditorTarget.Edit("v1", "Akcja"))
        settle()
        streamCalls[0].ok(listOf(dronA, dronC))
        viewCalls[0].ok(detail)
        sharingCalls[0].ok(privateView)
        assertEquals(listOf("a"), ready.draft.selected)
        assertEquals(listOf("Dron X", "Dron B"), ready.draft.original?.unavailable)
    }

    @Test fun aViewGoneWhileItIsReadClosesTheEditorAndSaysSo() {
        settle()
        request.open(EditorTarget.Edit("v1", "Akcja"))
        settle()
        streamCalls[0].ok(streams)
        viewCalls[0].fail(gone)
        assertNull(request.target.value)
        assertEquals(listOf(EditorResult.VIEW_GONE), results)

        request.open(EditorTarget.Edit("v1", "Akcja"))
        settle()
        streamCalls[1].ok(streams)
        viewCalls[1].ok(detail)
        sharingCalls[0].fail(gone)
        assertNull(request.target.value)
        assertEquals(listOf(EditorResult.VIEW_GONE, EditorResult.VIEW_GONE), results)
    }

    @Test fun aFailedReadSaysWhatFailedAndOffersARetry() {
        settle()
        request.open(EditorTarget.Edit("v1", "Akcja"))
        settle()
        streamCalls[0].fail(network)
        assertEquals(EditorState.LoadFailed(LoadFailure.NETWORK), editor.state.value)
        editor.retryLoad()
        settle()
        streamCalls[1].fail(ViewerApiError.Unexpected(500, "internal_error"))
        assertEquals(EditorState.LoadFailed(LoadFailure.STREAMS), editor.state.value)
        editor.retryLoad()
        settle()
        streamCalls[2].ok(streams)
        viewCalls[0].fail(ViewerApiError.Unexpected(429, "rate_limited"))
        assertEquals(EditorState.LoadFailed(LoadFailure.VIEW), editor.state.value)
        editor.retryLoad()
        settle()
        assertEquals(EditorState.Loading, editor.state.value)
        streamCalls[3].ok(streams)
        viewCalls[1].ok(detail)
        sharingCalls[0].ok(privateView)
        assertEquals(ViewDraft.of(detail, privateView), ready.draft)
        assertEquals(EditorTarget.Edit("v1", "Akcja"), request.target.value)
    }

    @Test fun aNewViewIsCreatedWithItsTrimmedNameAndOrder() {
        openNew()
        editor.rename(" Akcja Odra ")
        editor.toggle("c")
        editor.toggle("a")
        editor.save()
        settle()
        assertTrue(ready.saving)
        assertEquals(listOf<Any?>(SERVER, TOKEN, "Akcja Odra", listOf("c", "a")), createCalls.single().args)
        createCalls[0].ok(ViewSummary("v9", "Akcja Odra", 2))
        assertNull(request.target.value)
        assertEquals(listOf(EditorResult.SAVED), results)
    }

    @Test fun aRenameSendsOnlyTheName() {
        openEdit()
        editor.rename("Odra")
        editor.save()
        settle()
        assertEquals(listOf<Any?>(SERVER, TOKEN, "v1", "Odra", null), updateCalls.single().args)
        updateCalls[0].ok(summary)
        assertEquals(listOf(EditorResult.SAVED), results)
    }

    @Test fun aChangedListAsksFirstWhenStreamsLeaveOrOthersSeeTheView() {
        openEdit(ViewSharing(listOf("Zespół A"), false))
        editor.move(1, 0)
        editor.save()
        settle()
        assertEquals(SavePlan.Replace(null, listOf("b", "a"), 1, Recipients.Shared(listOf("Zespół A"), false)), ready.confirm)
        assertEquals(0, updateCalls.size)
        editor.dismissConfirm()
        assertNull(ready.confirm)
        assertEquals(listOf("b", "a"), ready.draft.selected)
        editor.save()
        editor.confirmSave()
        editor.confirmSave()
        settle()
        assertEquals(listOf<Any?>(SERVER, TOKEN, "v1", null, listOf("b", "a")), updateCalls.single().args)
        assertNull(ready.confirm)
        updateCalls[0].ok(summary)
        assertEquals(listOf(EditorResult.SAVED), results)
    }

    @Test fun aPrivateViewWithEveryStreamInReachChangesWithoutAQuestion() {
        settle()
        request.open(EditorTarget.Edit("v1", "Akcja"))
        settle()
        streamCalls[0].ok(streams)
        viewCalls[0].ok(detail.copy(streams = detail.streams.filter { it.accessible }))
        sharingCalls[0].ok(privateView)
        editor.toggle("c")
        editor.save()
        settle()
        assertNull(ready.confirm)
        assertEquals(listOf<Any?>(SERVER, TOKEN, "v1", null, listOf("a", "b", "c")), updateCalls.single().args)
    }

    @Test fun eachSaveErrorShowsAndKeepsTheDraft() {
        mapOf(
            ViewerApiError.Unexpected(400, "invalid_name") to ViewFailure.INVALID_NAME,
            ViewerApiError.Unexpected(400, "invalid_streams") to ViewFailure.INVALID_STREAMS,
            network to ViewFailure.NETWORK,
            ViewerApiError.Unexpected(500, "internal_error") to ViewFailure.OTHER,
            ViewerApiError.Unexpected(400, "invalid_json") to ViewFailure.OTHER
        ).forEach { (error, failure) ->
            openNew()
            editor.rename("Akcja")
            editor.toggle("a")
            val draft = ready.draft
            editor.save()
            settle()
            createCalls.last().fail(error)
            assertEquals(EditorState.Ready(draft, rows, ready.names, saving = false, failure = failure), editor.state.value, "$error")
            assertEquals(EditorTarget.New, request.target.value)
            editor.rename("Akcja 2")
            assertNull(ready.failure)
            request.close()
            settle()
        }
        assertTrue(results.isEmpty())
    }

    @Test fun aViewDeletedMeanwhileClosesTheEditorAndSaysSo() {
        openEdit()
        editor.rename("Odra")
        editor.save()
        settle()
        updateCalls[0].fail(gone)
        assertNull(request.target.value)
        assertEquals(listOf(EditorResult.VIEW_GONE), results)
    }

    @Test fun aStreamThatLeftTheUsersReachIsTakenOutAfterTheServerRefusesIt() {
        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.toggle("c")
        editor.save()
        settle()
        createCalls[0].fail(ViewerApiError.Unexpected(400, "stream_not_visible"))
        assertTrue(ready.saving)
        streamCalls[1].ok(listOf(dronA, dronB))
        assertEquals(listOf("a"), ready.draft.selected)
        assertEquals(ViewFailure.STREAM_NOT_VISIBLE, ready.failure)
        assertEquals(listOf("Dron C"), ready.unchecked)
        assertEquals(EditorText(R.string.app_view_error_not_visible, "Dron C"), saveFailureText(ViewFailure.STREAM_NOT_VISIBLE, ready.unchecked))
        assertFalse(ready.saving)
        assertEquals(listOf("a", "b"), ready.rows.map { it.id })
        editor.save()
        settle()
        assertEquals(listOf<Any?>(SERVER, TOKEN, "Akcja", listOf("a")), createCalls[1].args)
        assertNull(ready.failure)
        assertEquals(emptyList(), ready.unchecked)
    }

    @Test fun aStreamOfTheViewThatLeftTheUsersReachIsNamedAndSetAside() {
        openEdit()
        editor.toggle("c")
        editor.save()
        settle()
        assertEquals(SavePlan.Replace(null, listOf("a", "b", "c"), 1, null), ready.confirm)
        editor.confirmSave()
        settle()
        updateCalls[0].fail(ViewerApiError.Unexpected(400, "stream_not_visible"))
        streamCalls[1].ok(listOf(dronA, dronC))
        assertEquals(listOf("Dron B"), ready.unchecked)
        assertEquals(listOf("a", "c"), ready.draft.selected)
        assertEquals(listOf("Dron X", "Dron B"), ready.draft.original?.unavailable)
        editor.move(1, 0)
        assertNull(ready.failure)
        assertEquals(emptyList(), ready.unchecked)
    }

    @Test fun aStreamListThatCannotBeReadAfterARefusalKeepsTheDraft() {
        openNew()
        editor.rename("Akcja")
        editor.toggle("c")
        editor.save()
        settle()
        createCalls[0].fail(ViewerApiError.Unexpected(400, "stream_not_visible"))
        streamCalls[1].fail(network)
        assertEquals(listOf("c"), ready.draft.selected)
        assertEquals(ViewFailure.STREAM_NOT_VISIBLE, ready.failure)
        assertEquals(emptyList(), ready.unchecked)
        assertEquals(EditorText(R.string.app_view_error_streams), saveFailureText(ViewFailure.STREAM_NOT_VISIBLE, ready.unchecked))
        assertFalse(ready.saving)
    }

    // On the main thread a session that ends inside a call closes the editor before the call returns: the call's own result must not
    // land on the closed editor.
    @Test fun whatACallThatEndedTheSessionBringsBackIsDropped() {
        val dispatcher = StepDispatcher(immediate = true)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val session = FakeSession()
        val request = ViewEditorRequest()
        val editor = newEditor(scope, session, request)
        try {
            dispatcher.runAll()
            request.open(EditorTarget.Edit("v1", "Akcja"))
            dispatcher.runAll()
            streamCalls[0].answer.completeExceptionally(ViewerApiError.Unauthorized())
            dispatcher.runAll()
            assertFalse(session.state.value)
            assertNull(request.target.value)
            assertEquals(EditorState.Loading, editor.state.value)
        } finally {
            scope.cancel()
            dispatcher.runAll()
        }
    }

    @Test fun nothingIsSentWhileInvalidUnchangedOrSaving() {
        openEdit()
        editor.save()
        editor.rename(" ")
        editor.save()
        settle()
        assertEquals(0, updateCalls.size)
        editor.rename("Odra")
        editor.save()
        editor.save()
        editor.rename("Inna")
        editor.toggle("c")
        settle()
        assertEquals(1, updateCalls.size)
        assertEquals("Odra", ready.draft.name)
        assertEquals(listOf("a", "b"), ready.draft.selected)
    }

    @Test fun leavingWithChangesAsksFirst() {
        openEdit()
        editor.cancel()
        assertNull(request.target.value)
        settle()

        openEdit()
        editor.toggle("c")
        editor.cancel()
        assertTrue(ready.leaving)
        assertEquals(EditorTarget.Edit("v1", "Akcja"), request.target.value)
        editor.dismissLeave()
        assertFalse(ready.leaving)
        editor.cancel()
        editor.confirmLeave()
        assertNull(request.target.value)
        assertTrue(results.isEmpty())
    }

    @Test fun leavingWhileSavingIsNotPossible() {
        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.save()
        settle()
        editor.cancel()
        editor.confirmLeave()
        assertEquals(EditorTarget.New, request.target.value)
    }

    @Test fun aClosedEditorDropsWhatIsUnderWayAndOpensAfresh() {
        settle()
        request.open(EditorTarget.Edit("v1", "Akcja"))
        settle()
        editor.cancel()
        settle()
        assertNull(request.target.value)
        streamCalls[0].ok(streams)
        assertEquals(EditorState.Loading, editor.state.value)
        assertEquals(0, viewCalls.size)
        openNew()
        assertEquals(ViewDraft("", emptyList(), null), ready.draft)
    }

    @Test fun anEndedSessionClosesTheEditorWithoutAResult() {
        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.save()
        settle()
        createCalls[0].fail(ViewerApiError.AccountBlocked())
        assertNull(request.target.value)
        assertEquals(EditorState.Loading, editor.state.value)
        assertTrue(results.isEmpty())
    }

    @Test fun everyCallGoesThroughTheSession() {
        openEdit()
        editor.rename("Odra")
        editor.save()
        settle()
        updateCalls.last().ok(summary)
        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.save()
        settle()
        assertEquals(6, session.calls)
        (streamCalls + viewCalls + sharingCalls + updateCalls + createCalls).forEach { assertEquals(listOf<Any?>(SERVER, TOKEN), it.args.take(2)) }
    }

    // Spec 10.1 and 10.2: step 1 with an empty filter, for every opening, a new view and a saved one alike.
    @Test fun everyOpeningStartsOnTheStreamsWithAnEmptyFilter() {
        openNew()
        assertEquals(EditorStep.STREAMS, ready.step)
        assertEquals(StreamFilter(), ready.filter)
        editor.toggle("a")
        editor.toggle("c")
        editor.proceed()
        assertTrue(ready.focusName)
        editor.search("dron")
        editor.rename("Akcja")
        editor.next()
        assertEquals(EditorStep.ORDER, ready.step)
        request.close()
        settle()

        openNew()
        assertEquals(EditorState.Ready(ViewDraft("", emptyList(), null), rows, mapOf("a" to "Dron A", "b" to "Dron B", "c" to "Dron C")), ready)
        assertFalse(ready.nameMissing || ready.focusName)
        assertEquals(EditorStep.STREAMS, ready.step)
        assertEquals(StreamFilter(), ready.filter)
        request.close()
        settle()

        openEdit()
        assertEquals(EditorStep.STREAMS, ready.step)
        assertEquals(StreamFilter(), ready.filter)
    }

    @Test fun theOrderFollowsOnlyANamedChoiceOfTwoStreamsOrMore() {
        openNew()
        editor.next()
        assertEquals(EditorStep.STREAMS, ready.step)
        editor.toggle("a")
        editor.toggle("c")
        editor.next()
        assertEquals(EditorStep.STREAMS, ready.step)
        editor.rename("Akcja")
        editor.toggle("c")
        editor.next()
        assertEquals(EditorStep.STREAMS, ready.step)
        editor.toggle("c")
        editor.next()
        assertEquals(EditorStep.ORDER, ready.step)
        assertEquals(listOf("a", "c"), ready.draft.selected)
        editor.next()
        assertEquals(EditorStep.ORDER, ready.step)
    }

    // Spec 10.1: one chosen stream skips the order, step 1's button saves it as before.
    @Test fun oneChosenStreamIsSavedFromStepOne() {
        openNew()
        editor.rename("Akcja")
        editor.toggle("b")
        assertTrue(ready.draft.skipsOrder)
        editor.proceed()
        settle()
        assertEquals(EditorStep.STREAMS, ready.step)
        assertEquals(listOf<Any?>(SERVER, TOKEN, "Akcja", listOf("b")), createCalls.single().args)
    }

    // Step 1's button waits for the streams only: a tap without a name asks for it (the screen scrolls to the field and focuses it) and
    // goes nowhere. The field shows its error until the name is typed again.
    @Test fun stepOnesButtonWithoutANameAsksForIt() {
        openNew()
        editor.toggle("a")
        editor.toggle("c")
        editor.proceed()
        assertEquals(EditorStep.STREAMS, ready.step)
        assertTrue(ready.nameMissing)
        assertTrue(ready.focusName)
        editor.nameFocused()
        assertFalse(ready.focusName)
        assertTrue(ready.nameMissing)
        editor.toggle("b")
        assertTrue(ready.nameMissing)
        editor.rename(" ")
        assertFalse(ready.nameMissing)
        editor.proceed()
        assertTrue(ready.nameMissing && ready.focusName)
        editor.rename("Akcja")
        assertFalse(ready.nameMissing)
        editor.proceed()
        assertEquals(EditorStep.ORDER, ready.step)
        assertEquals(0, createCalls.size)
    }

    // Saving without a name stays impossible.
    @Test fun oneStreamWithoutANameIsNotSaved() {
        openNew()
        editor.toggle("a")
        editor.proceed()
        settle()
        assertTrue(ready.nameMissing)
        editor.save()
        settle()
        assertEquals(0, createCalls.size)
        editor.rename("Akcja")
        editor.proceed()
        settle()
        assertEquals(listOf<Any?>(SERVER, TOKEN, "Akcja", listOf("a")), createCalls.single().args)
    }

    @Test fun stepOnesButtonDoesNothingWhileDisabledOrInTheOrder() {
        openNew()
        editor.proceed()
        assertFalse(ready.nameMissing)
        editor.rename("Akcja")
        editor.toggle("a")
        editor.toggle("c")
        editor.next()
        editor.proceed()
        settle()
        assertEquals(EditorStep.ORDER, ready.step)
        assertEquals(0, createCalls.size)
    }

    // A refusal's fresh list can take the chosen team away: the filter drops it, as the "Streams" list does on its re-read.
    @Test fun aRefusalThatTakesTheChosenTeamAwayDropsIt() {
        val rescue = TeamRef("t1", "Ratownicy")
        settle()
        request.open(EditorTarget.New)
        settle()
        streamCalls.last().ok(listOf(dronA.copy(team = rescue), dronC.copy(team = TeamRef("t2", "Straż")), dronB))
        editor.chooseTeam(TeamChoice.Team("Straż"))
        editor.rename("Akcja")
        editor.toggle("a")
        editor.toggle("c")
        editor.next()
        editor.save()
        settle()
        createCalls[0].fail(ViewerApiError.Unexpected(400, "stream_not_visible"))
        streamCalls.last().ok(listOf(dronA.copy(team = rescue), dronB))
        assertEquals(TeamChoice.All, ready.filter.team)
    }

    // Back (the arrow, system Back, "Back") from the order is step 1 as it was left; from step 1 it closes as it always did.
    @Test fun backFromTheOrderKeepsTheDraftAndTheFilter() {
        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.toggle("c")
        editor.search("dron")
        editor.chooseTeam(TeamChoice.NoTeam)
        editor.showOnlineOnly(true)
        val filter = StreamFilter("dron", TeamChoice.NoTeam, onlineOnly = true)
        assertEquals(filter, ready.filter)
        editor.next()
        editor.move(1, 0)
        editor.back()
        assertEquals(EditorStep.STREAMS, ready.step)
        assertEquals(ViewDraft("Akcja", listOf("c", "a"), null), ready.draft)
        assertEquals(filter, ready.filter)
        editor.next()
        assertEquals(listOf("c", "a"), ready.draft.selected)
        editor.back()
        editor.back()
        assertTrue(ready.leaving)
        assertEquals(EditorTarget.New, request.target.value)
        editor.dismissLeave()
        assertEquals(EditorStep.STREAMS, ready.step)
        editor.back()
        editor.confirmLeave()
        assertNull(request.target.value)
    }

    @Test fun backFromAnUnchangedStepOneCloses() {
        openEdit()
        editor.next()
        assertEquals(EditorStep.ORDER, ready.step)
        editor.back()
        assertEquals(EditorTarget.Edit("v1", "Akcja"), request.target.value)
        editor.back()
        assertNull(request.target.value)
        assertTrue(results.isEmpty())
    }

    // Spec 10.1: "Edit" orders from the saved order, a stream chosen in step 1 goes last and an unchosen one leaves.
    @Test fun aSavedViewIsOrderedFromItsSavedOrderWithNewlyChosenStreamsLast() {
        openEdit()
        editor.toggle("c")
        editor.next()
        assertEquals(EditorStep.ORDER, ready.step)
        assertEquals(listOf("a", "b", "c"), ready.draft.selected)
        editor.move(2, 0)
        editor.back()
        editor.toggle("a")
        editor.next()
        assertEquals(listOf("c", "b"), ready.draft.selected)
        editor.save()
        settle()
        assertEquals(SavePlan.Replace(null, listOf("c", "b"), 1, null), ready.confirm)
    }

    // Spec 10.2: the filter shows fewer rows; what is chosen stays chosen, counted and saved.
    @Test fun aStreamHiddenByTheFilterStaysChosen() {
        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.toggle("b")
        editor.search("c")
        editor.showOnlineOnly(true)
        assertEquals(listOf("c"), ready.filter.applyTo(ready.rows, Locale.ROOT).rows.map { it.id })
        assertEquals(listOf("a", "b"), ready.draft.selected)
        assertEquals(2, ready.draft.viewCount)
        editor.toggle("c")
        editor.next()
        editor.save()
        settle()
        assertEquals(listOf<Any?>(SERVER, TOKEN, "Akcja", listOf("a", "b", "c")), createCalls.single().args)
    }

    // The filter is not the view: closing asks nothing for it, and it leaves a save error on screen.
    @Test fun aFilterIsNoChangeOfTheView() {
        openEdit()
        editor.search("x")
        editor.chooseTeam(TeamChoice.Team("Zespół A"))
        editor.showOnlineOnly(true)
        assertFalse(ready.draft.changed)
        editor.cancel()
        assertNull(request.target.value)
        settle()

        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.save()
        settle()
        createCalls[0].fail(network)
        editor.search("dron")
        assertEquals(ViewFailure.NETWORK, ready.failure)
        assertEquals("dron", ready.filter.query)
    }

    @Test fun theStepsDoNotChangeWhileSaving() {
        openEdit()
        editor.toggle("c")
        editor.next()
        editor.save()
        settle()
        editor.confirmSave()
        settle()
        assertTrue(ready.saving)
        editor.back()
        assertEquals(EditorStep.ORDER, ready.step)
        assertEquals(EditorTarget.Edit("v1", "Akcja"), request.target.value)
        editor.search("dron")
        assertEquals("dron", ready.filter.query)
        updateCalls[0].ok(summary)
        assertEquals(listOf(EditorResult.SAVED), results)
    }

    // A refusal can leave one stream or none, which have no order to show: step 1 shows what was unchecked.
    @Test fun aRefusalThatLeavesAtMostOneStreamReturnsToStepOne() {
        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.toggle("c")
        editor.next()
        editor.save()
        settle()
        createCalls[0].fail(ViewerApiError.Unexpected(400, "stream_not_visible"))
        streamCalls.last().ok(listOf(dronA, dronB))
        assertEquals(listOf("a"), ready.draft.selected)
        assertEquals(EditorStep.STREAMS, ready.step)
        assertEquals(ViewFailure.STREAM_NOT_VISIBLE, ready.failure)
        request.close()
        settle()

        openNew()
        editor.rename("Akcja")
        editor.toggle("a")
        editor.toggle("b")
        editor.toggle("c")
        editor.next()
        editor.save()
        settle()
        createCalls[1].fail(ViewerApiError.Unexpected(400, "stream_not_visible"))
        streamCalls.last().ok(listOf(dronA, dronB))
        assertEquals(listOf("a", "b"), ready.draft.selected)
        assertEquals(EditorStep.ORDER, ready.step)
    }

    @Test fun everySaveFailureHasItsWords() {
        assertEquals(
            mapOf(
                ViewFailure.GONE to EditorText(R.string.app_views_gone),
                ViewFailure.INVALID_NAME to EditorText(R.string.app_view_error_name),
                ViewFailure.INVALID_STREAMS to EditorText(R.string.app_view_error_streams),
                ViewFailure.STREAM_NOT_VISIBLE to EditorText(R.string.app_view_error_not_visible, "Dron B, Dron C"),
                ViewFailure.NETWORK to EditorText(R.string.app_preview_server_unreachable),
                ViewFailure.SESSION to EditorText(R.string.app_view_error_save),
                ViewFailure.OTHER to EditorText(R.string.app_view_error_save)
            ),
            ViewFailure.entries.associateWith { saveFailureText(it, listOf("Dron B", "Dron C")) }
        )
        assertEquals(EditorText(R.string.app_view_error_streams), saveFailureText(ViewFailure.STREAM_NOT_VISIBLE, emptyList()))
        assertEquals(
            mapOf(
                LoadFailure.NETWORK to R.string.app_preview_server_unreachable,
                LoadFailure.STREAMS to R.string.app_preview_list_error,
                LoadFailure.VIEW to R.string.app_view_load_error
            ),
            LoadFailure.entries.associateWith { it.text() }
        )
    }

    @Test fun noViewContentOrTokenInTheLog() {
        val lines = TestLogger.capture {
            settle()
            request.open(EditorTarget.Edit("v1", "Akcja"))
            settle()
            streamCalls.last().fail(network)
            editor.retryLoad(); settle()
            streamCalls.last().ok(streams); viewCalls.last().ok(detail); sharingCalls.last().fail(network)
            editor.rename("Odra Tajna"); editor.save(); settle()
            updateCalls.last().fail(ViewerApiError.Unexpected(400, "stream_not_visible"))
            streamCalls.last().fail(ViewerApiError.Unexpected(500, "internal_error"))
            editor.save(); settle(); updateCalls.last().fail(gone)
        }
        lines.forEach { line ->
            listOf(TOKEN, "Bearer", "v1", "Akcja", "Odra Tajna", "Dron").forEach { assertFalse(it in line, "$it in: $line") }
        }
    }

    private companion object {
        const val SERVER = "https://s.example"
        const val TOKEN = "tok-3f9a"
    }
}
