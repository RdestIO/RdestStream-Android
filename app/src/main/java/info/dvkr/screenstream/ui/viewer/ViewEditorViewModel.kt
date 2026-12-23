package info.dvkr.screenstream.ui.viewer

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import info.dvkr.screenstream.R
import info.dvkr.screenstream.auth.AuthorizedCalls
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.viewer.StreamFilter
import info.dvkr.screenstream.viewer.StreamRow
import info.dvkr.screenstream.viewer.StreamRows
import info.dvkr.screenstream.viewer.TeamChoice
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.ViewerStream
import info.dvkr.screenstream.viewer.views.EditorResult
import info.dvkr.screenstream.viewer.views.EditorTarget
import info.dvkr.screenstream.viewer.views.SavePlan
import info.dvkr.screenstream.viewer.views.ViewDetail
import info.dvkr.screenstream.viewer.views.ViewDraft
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import info.dvkr.screenstream.viewer.views.ViewFailure
import info.dvkr.screenstream.viewer.views.ViewSharing
import info.dvkr.screenstream.viewer.views.ViewSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

internal enum class LoadFailure { NETWORK, STREAMS, VIEW }

internal enum class EditorStep { STREAMS, ORDER }

internal sealed interface EditorState {
    data object Loading : EditorState

    data class LoadFailed(val failure: LoadFailure) : EditorState

    /**
     * [rows]: the streams the user can choose; [names]: the name of every stream of [draft] by id. [failure]: why the last save failed;
     * [unchecked]: the streams it took out of the draft. [confirm]: a save waiting for its question. [leaving]: a close waiting for its
     * question. [step] and [filter] start afresh with each opening. [nameMissing]: the first step's button was tapped without a name, until
     * the name changes. [focusName]: the screen is to bring the name field into view and focus it.
     */
    data class Ready(
        val draft: ViewDraft,
        val rows: List<StreamRow>,
        val names: Map<String, String>,
        val saving: Boolean = false,
        val failure: ViewFailure? = null,
        val unchecked: List<String> = emptyList(),
        val confirm: SavePlan.Replace? = null,
        val leaving: Boolean = false,
        val step: EditorStep = EditorStep.STREAMS,
        val filter: StreamFilter = StreamFilter(),
        val nameMissing: Boolean = false,
        val focusName: Boolean = false
    ) : EditorState
}

internal data class EditorText(@param:StringRes val id: Int, val arg: String? = null)

/** Why a save failed, in words; a refused stream by the names of the streams [unchecked] after it, when there are any. */
internal fun saveFailureText(failure: ViewFailure, unchecked: List<String>): EditorText = when (failure) {
    ViewFailure.INVALID_NAME -> EditorText(R.string.app_view_error_name)
    ViewFailure.INVALID_STREAMS -> EditorText(R.string.app_view_error_streams)
    ViewFailure.STREAM_NOT_VISIBLE ->
        if (unchecked.isEmpty()) EditorText(R.string.app_view_error_streams) else EditorText(R.string.app_view_error_not_visible, unchecked.joinToString(", "))
    ViewFailure.NETWORK -> EditorText(R.string.app_preview_server_unreachable)
    ViewFailure.GONE -> EditorText(R.string.app_views_gone)
    ViewFailure.SESSION, ViewFailure.OTHER -> EditorText(R.string.app_view_error_save)
}

@StringRes
internal fun LoadFailure.text(): Int = when (this) {
    LoadFailure.NETWORK -> R.string.app_preview_server_unreachable
    LoadFailure.STREAMS -> R.string.app_preview_list_error
    LoadFailure.VIEW -> R.string.app_view_load_error
}

internal class ViewEditorViewModel(
    authorized: AuthorizedCalls,
    viewerApi: ViewerApi,
    pairingSettings: PairingSettings,
    request: ViewEditorRequest
) : ViewModel() {

    private val editor = ViewEditor(
        scope = viewModelScope,
        authorized = authorized,
        streams = viewerApi::streams,
        view = viewerApi::view,
        sharing = viewerApi::viewSharing,
        create = viewerApi::createView,
        update = viewerApi::updateView,
        pairing = {
            pairingSettings.loaded.first { it }
            pairingSettings.data.value
        },
        request = request
    )

    val state: StateFlow<EditorState> = editor.state

    fun rename(name: String) = editor.rename(name)

    fun toggle(id: String) = editor.toggle(id)

    fun move(from: Int, to: Int) = editor.move(from, to)

    fun proceed() = editor.proceed()

    fun nameFocused() = editor.nameFocused()

    fun back() = editor.back()

    fun search(query: String) = editor.search(query)

    fun chooseTeam(team: TeamChoice) = editor.chooseTeam(team)

    fun showOnlineOnly(onlineOnly: Boolean) = editor.showOnlineOnly(onlineOnly)

    fun save() = editor.save()

    fun confirmSave() = editor.confirmSave()

    fun dismissConfirm() = editor.dismissConfirm()

    fun cancel() = editor.cancel()

    fun confirmLeave() = editor.confirmLeave()

    fun dismissLeave() = editor.dismissLeave()

    fun retryLoad() = editor.retryLoad()
}

/**
 * The view editor: each new [ViewEditorRequest.target] reads the user's streams and, for a saved view, the view and its sharing. A save
 * sends what [ViewDraft.plan] says and closes the editor; a failure keeps the draft. A view gone on the server closes the editor with
 * [EditorResult.VIEW_GONE], an ended session without a result. Every call runs inside the session's [AuthorizedCalls.authorized]. [scope]
 * runs on one thread, as `viewModelScope` does.
 */
internal class ViewEditor(
    private val scope: CoroutineScope,
    private val authorized: AuthorizedCalls,
    private val streams: suspend (serverBaseUrl: String, accessToken: String) -> List<ViewerStream>,
    private val view: suspend (serverBaseUrl: String, accessToken: String, viewId: String) -> ViewDetail,
    private val sharing: suspend (serverBaseUrl: String, accessToken: String, viewId: String) -> ViewSharing,
    private val create: suspend (serverBaseUrl: String, accessToken: String, name: String, streamIds: List<String>) -> ViewSummary,
    private val update: suspend (serverBaseUrl: String, accessToken: String, viewId: String, name: String?, streamIds: List<String>?) -> ViewSummary,
    private val pairing: suspend () -> PairingSettings.Data,
    private val request: ViewEditorRequest,
    private val locale: () -> Locale = Locale::getDefault
) {

    private val mutableState = MutableStateFlow<EditorState>(EditorState.Loading)
    private var target: EditorTarget? = null
    private var work: Job? = null

    val state: StateFlow<EditorState> = mutableState.asStateFlow()

    init {
        scope.launch {
            request.target.collect { next ->
                work?.cancel()
                target = next
                mutableState.value = EditorState.Loading
                if (next != null) load(next)
            }
        }
        scope.launch {
            authorized.loggedIn.distinctUntilChanged().collect { loggedIn -> if (!loggedIn) request.close() }
        }
    }

    fun rename(name: String) = change { it.copy(draft = it.draft.rename(name), nameMissing = false) }

    fun toggle(id: String) = change { it.copy(draft = it.draft.toggle(id)) }

    fun move(from: Int, to: Int) = change { it.copy(draft = it.draft.move(from, to)) }

    /** The first step's button: without a name it asks for one; with one it saves one stream or none and goes on to the order with more. */
    fun proceed() {
        val ready = mutableState.value as? EditorState.Ready ?: return
        if (ready.saving || ready.step != EditorStep.STREAMS || !ready.draft.canGoOn) return
        when {
            ready.draft.trimmedName.isEmpty() -> mutableState.value = ready.copy(nameMissing = true, focusName = true)
            ready.draft.skipsOrder -> save()
            else -> next()
        }
    }

    fun nameFocused() {
        mutableState.update { if (it is EditorState.Ready) it.copy(focusName = false) else it }
    }

    /** To the order, with a name and two streams or more; one stream or none is saved from the first step. */
    fun next() {
        mutableState.update { state ->
            if (state is EditorState.Ready && !state.saving && state.step == EditorStep.STREAMS && state.draft.canOrder) {
                state.copy(step = EditorStep.ORDER)
            } else {
                state
            }
        }
    }

    /** From the order to the first step as it was left; from the first step as [cancel]. Nothing while a save is under way. */
    fun back() {
        if ((mutableState.value as? EditorState.Ready)?.step != EditorStep.ORDER) return cancel()
        mutableState.update { if (it is EditorState.Ready && !it.saving) it.copy(step = EditorStep.STREAMS) else it }
    }

    fun search(query: String) = changeFilter { it.copy(query = query) }

    fun chooseTeam(team: TeamChoice) = changeFilter { it.copy(team = team) }

    fun showOnlineOnly(onlineOnly: Boolean) = changeFilter { it.copy(onlineOnly = onlineOnly) }

    /** A list change that takes streams out of reach away or reaches others asks first. */
    fun save() {
        val ready = mutableState.value as? EditorState.Ready ?: return
        if (ready.saving || ready.confirm != null) return
        val plan = ready.draft.plan() ?: return
        if (plan is SavePlan.Replace && plan.needsConfirmation) {
            mutableState.value = ready.copy(confirm = plan, failure = null, unchecked = emptyList())
        } else {
            send(ready, plan)
        }
    }

    fun confirmSave() {
        val ready = mutableState.value as? EditorState.Ready ?: return
        val plan = ready.confirm ?: return
        if (!ready.saving) send(ready, plan)
    }

    fun dismissConfirm() {
        mutableState.update { if (it is EditorState.Ready && !it.saving) it.copy(confirm = null) else it }
    }

    /** Asks first when the draft has changes; nothing while a save is under way. */
    fun cancel() {
        val ready = mutableState.value as? EditorState.Ready
        when {
            ready == null -> request.close()
            ready.saving -> Unit
            ready.draft.changed -> mutableState.value = ready.copy(leaving = true)
            else -> request.close()
        }
    }

    fun confirmLeave() {
        val ready = mutableState.value as? EditorState.Ready ?: return
        if (ready.leaving) request.close()
    }

    fun dismissLeave() {
        mutableState.update { if (it is EditorState.Ready) it.copy(leaving = false) else it }
    }

    fun retryLoad() {
        val target = target ?: return
        if (mutableState.value !is EditorState.LoadFailed) return
        mutableState.value = EditorState.Loading
        load(target)
    }

    private fun change(edit: (EditorState.Ready) -> EditorState.Ready) {
        mutableState.update { if (it is EditorState.Ready && !it.saving) edit(it).copy(failure = null, unchecked = emptyList()) else it }
    }

    // Not a change of the draft: a close asks nothing for it and a save's failure stays.
    private fun changeFilter(edit: (StreamFilter) -> StreamFilter) {
        mutableState.update { if (it is EditorState.Ready) it.copy(filter = edit(it.filter)) else it }
    }

    private fun load(target: EditorTarget) {
        work = scope.launch {
            val listed = read(LoadFailure.STREAMS) ?: return@launch
            val names = listed.associateNames()
            val draft = when (target) {
                EditorTarget.New -> ViewDraft("", emptyList(), null)
                is EditorTarget.Edit -> {
                    val detail = call { server, token -> view(server, token, target.viewId) }
                        .getOrElse { failure -> return@launch loadFailed(failure, LoadFailure.VIEW) }
                    val viewSharing = call { server, token -> sharing(server, token, target.viewId) }
                    if (viewSharing.failure() == ViewFailure.GONE) return@launch request.close(EditorResult.VIEW_GONE)
                    detail.streams.forEach { names.putIfAbsent(it.id, it.name) }
                    ViewDraft.of(detail, viewSharing.getOrNull())
                }
            }
            mutableState.value = EditorState.Ready(draft.keepVisible(listed.rows.ids(), names), listed.rows, names)
        }
    }

    private fun send(ready: EditorState.Ready, plan: SavePlan) {
        val viewId = ready.draft.original?.viewId
        mutableState.value = ready.copy(saving = true, failure = null, unchecked = emptyList(), confirm = null)
        work = scope.launch {
            val result = call { server, token ->
                when (plan) {
                    is SavePlan.Create -> create(server, token, plan.name, plan.streamIds)
                    is SavePlan.Rename -> update(server, token, checkNotNull(viewId), plan.name, null)
                    is SavePlan.Replace -> update(server, token, checkNotNull(viewId), plan.name, plan.streamIds)
                }
            }
            when (val failure = result.failure()) {
                null -> request.close(EditorResult.SAVED)
                ViewFailure.GONE -> request.close(EditorResult.VIEW_GONE)
                ViewFailure.STREAM_NOT_VISIBLE -> {
                    // A chosen stream has left the user's reach: the list is read again and what is gone is no longer chosen.
                    val listed = read(failedAs = null)
                    mutableState.update { state ->
                        if (state !is EditorState.Ready) return@update state
                        if (listed == null) return@update state.copy(saving = false, failure = failure)
                        val names = state.names + listed.associateNames()
                        val visible = listed.rows.ids()
                        val draft = state.draft.keepVisible(visible, names)
                        state.copy(
                            draft = draft,
                            rows = listed.rows,
                            names = names,
                            saving = false,
                            failure = failure,
                            unchecked = state.draft.unreachable(visible, names),
                            filter = state.filter.settled(listed.rows),
                            // What is left may have no order to show: the first step shows what was unchecked.
                            step = if (draft.skipsOrder) EditorStep.STREAMS else state.step
                        )
                    }
                }

                else -> mutableState.update { if (it is EditorState.Ready) it.copy(saving = false, failure = failure) else it }
            }
        }
    }

    private class Listed(val streams: List<ViewerStream>, val rows: List<StreamRow>) {
        fun associateNames(): MutableMap<String, String> = LinkedHashMap<String, String>().apply { streams.forEach { putIfAbsent(it.id, it.name) } }
    }

    private fun List<StreamRow>.ids(): Set<String> = mapTo(HashSet()) { it.id }

    /** The user's streams; null after a failure, which shows as [failedAs] when that is set. */
    private suspend fun read(failedAs: LoadFailure?): Listed? {
        val pairing = pairing()
        return call { server, token -> server to streams(server, token) }.fold(
            onSuccess = { (server, listed) -> Listed(listed, StreamRows.build(listed, server, pairing, locale())) },
            onFailure = { failure ->
                if (failedAs != null) loadFailed(failure, failedAs)
                null
            }
        )
    }

    private fun loadFailed(error: Throwable, failedAs: LoadFailure) {
        when (ViewFailure.of(error)) {
            ViewFailure.GONE -> request.close(EditorResult.VIEW_GONE)
            ViewFailure.NETWORK -> mutableState.value = EditorState.LoadFailed(LoadFailure.NETWORK)
            else -> mutableState.value = EditorState.LoadFailed(failedAs)
        }
    }

    private suspend fun <T> call(block: suspend (serverBaseUrl: String, accessToken: String) -> T): Result<T> {
        val result = try {
            Result.success(authorized.authorized(block))
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            Result.failure(cause)
        }
        // A session that ended inside the call has already closed the editor and cancelled this job.
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun Result<*>.failure(): ViewFailure? = exceptionOrNull()?.let(ViewFailure::of)
}
