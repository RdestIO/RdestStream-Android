package info.dvkr.screenstream.ui.tabs.preview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import info.dvkr.screenstream.auth.AuthorizedCalls
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.grid.ViewGridController
import info.dvkr.screenstream.viewer.views.DeleteWarning
import info.dvkr.screenstream.viewer.views.EditorResult
import info.dvkr.screenstream.viewer.views.EditorTarget
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import info.dvkr.screenstream.viewer.views.ViewFailure
import info.dvkr.screenstream.viewer.views.ViewList
import info.dvkr.screenstream.viewer.views.ViewListState
import info.dvkr.screenstream.viewer.views.ViewRow
import info.dvkr.screenstream.viewer.views.ViewSharing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The delete confirmation of an own view; [warning] is null while its sharing is read. */
internal data class DeleteDialog(val viewId: String, val name: String, val warning: DeleteWarning?)

internal enum class ViewsMessage { VIEW_GONE, DELETE_FAILED }

internal class ViewsViewModel(authorized: AuthorizedCalls, viewerApi: ViewerApi, editor: ViewEditorRequest, grid: ViewGridController) : ViewModel() {

    private val views = ViewsList(viewModelScope, authorized, viewerApi::views, viewerApi::viewSharing, viewerApi::deleteView, editor)

    private val gridHook = ViewsGridHook(viewModelScope, grid, views::viewGone)

    val list: StateFlow<ViewListState> = views.list

    /** A pull to refresh is under way. */
    val refreshing: StateFlow<Boolean> = views.refreshing

    val deleting: StateFlow<DeleteDialog?> = views.deleting

    val deletingId: StateFlow<String?> = views.deletingId

    val message: StateFlow<ViewsMessage?> = views.message

    fun shown() = views.shown()

    fun refresh() = views.refresh()

    /** The view of a tapped row as a grid of [perPage] tiles a page. */
    fun open(row: ViewRow, perPage: Int) = gridHook.open(row, perPage)

    /** The grid closed because its view is gone. */
    fun viewGone() = views.viewGone()

    fun newView() = views.newView()

    fun edit(row: ViewRow.Own) = views.edit(row)

    fun askDelete(row: ViewRow.Own) = views.askDelete(row)

    fun confirmDelete() = views.confirmDelete()

    fun dismissDelete() = views.dismissDelete()

    fun dismissMessage() = views.dismissMessage()
}

/** A tapped row opens its view in [grid]; a view the grid found gone is reported through [viewGone]. [scope] runs on one thread. */
internal class ViewsGridHook(scope: CoroutineScope, private val grid: ViewGridController, viewGone: () -> Unit) {

    init {
        scope.launch {
            grid.viewGone.collect { gone ->
                if (gone) {
                    viewGone()
                    grid.consumeViewGone()
                }
            }
        }
    }

    fun open(row: ViewRow, perPage: Int) {
        when (row) {
            is ViewRow.Own -> grid.open(row.id, row.name, perPage)
            is ViewRow.Shared -> grid.open(row.id, row.name, perPage)
            ViewRow.SharedHeader -> Unit
        }
    }
}

/**
 * The Preview tab's views: read at each showing, on a pull and after a change, never on a timer; a newer read replaces one under way. A
 * view deleted here leaves the list at once. Every call runs inside the session's [AuthorizedCalls.authorized]; when the session ends the
 * list empties and whatever is under way is dropped. [scope] runs on one thread, as `viewModelScope` does.
 */
internal class ViewsList(
    private val scope: CoroutineScope,
    private val authorized: AuthorizedCalls,
    private val views: suspend (serverBaseUrl: String, accessToken: String) -> ViewList,
    private val sharing: suspend (serverBaseUrl: String, accessToken: String, viewId: String) -> ViewSharing,
    private val delete: suspend (serverBaseUrl: String, accessToken: String, viewId: String) -> Unit,
    private val editor: ViewEditorRequest
) {

    private val mutableList = MutableStateFlow<ViewListState>(ViewListState.Loading)
    private val mutableRefreshing = MutableStateFlow(false)
    private val mutableDeleting = MutableStateFlow<DeleteDialog?>(null)
    private val mutableDeletingId = MutableStateFlow<String?>(null)
    private val mutableMessage = MutableStateFlow<ViewsMessage?>(null)

    private var signedIn = false
    // Shown before the session was known: read once it is.
    private var showPending = false
    private var listed: ViewList? = null
    private var readJob: Job? = null
    private var sharingJob: Job? = null
    private var deleteJob: Job? = null
    private var deletes = 0

    val list: StateFlow<ViewListState> = mutableList.asStateFlow()

    val refreshing: StateFlow<Boolean> = mutableRefreshing.asStateFlow()

    val deleting: StateFlow<DeleteDialog?> = mutableDeleting.asStateFlow()

    /** The view whose delete is under way; no other can be deleted meanwhile. */
    val deletingId: StateFlow<String?> = mutableDeletingId.asStateFlow()

    val message: StateFlow<ViewsMessage?> = mutableMessage.asStateFlow()

    init {
        scope.launch {
            authorized.loggedIn.distinctUntilChanged().collect { loggedIn ->
                signedIn = loggedIn
                if (loggedIn) {
                    if (showPending) read()
                } else {
                    readJob?.cancel()
                    sharingJob?.cancel()
                    deleteJob?.cancel()
                    listed = null
                    mutableList.value = ViewListState.Loading
                    mutableRefreshing.value = false
                    mutableDeleting.value = null
                    mutableDeletingId.value = null
                    mutableMessage.value = null
                }
                showPending = false
            }
        }
        scope.launch {
            editor.results.collect { result ->
                if (!signedIn) return@collect
                if (result == EditorResult.VIEW_GONE) mutableMessage.value = ViewsMessage.VIEW_GONE
                read()
            }
        }
    }

    fun shown() {
        if (signedIn) read() else showPending = true
    }

    fun refresh() {
        if (!signedIn) return
        mutableRefreshing.value = true
        read()
    }

    fun viewGone() {
        if (!signedIn) return
        mutableMessage.value = ViewsMessage.VIEW_GONE
        read()
    }

    fun newView() {
        editor.open(EditorTarget.New)
    }

    fun edit(row: ViewRow.Own) {
        editor.open(EditorTarget.Edit(row.id, row.name))
    }

    /** Asks with what the view's sharing says; one question and one delete at a time. */
    fun askDelete(row: ViewRow.Own) {
        if (!signedIn || mutableDeleting.value != null || mutableDeletingId.value != null) return
        mutableDeleting.value = DeleteDialog(row.id, row.name, warning = null)
        sharingJob = scope.launch {
            val result = call { server, token -> sharing(server, token, row.id) }
            if (result.failure() == ViewFailure.GONE) {
                mutableDeleting.value = null
                gone(row.id)
            } else {
                mutableDeleting.update { if (it?.viewId == row.id) it.copy(warning = DeleteWarning.of(result)) else it }
            }
        }
    }

    /** Only once the question shows what deleting also ends. */
    fun confirmDelete() {
        val dialog = mutableDeleting.value ?: return
        if (dialog.warning == null || mutableDeletingId.value != null) return
        mutableDeleting.value = null
        mutableDeletingId.value = dialog.viewId
        val attempt = ++deletes
        deleteJob = scope.launch {
            try {
                when (call { server, token -> delete(server, token, dialog.viewId) }.failure()) {
                    null -> removed(dialog.viewId)
                    ViewFailure.GONE -> gone(dialog.viewId)
                    // The session has ended and says so itself.
                    ViewFailure.SESSION -> Unit
                    else -> {
                        mutableMessage.value = ViewsMessage.DELETE_FAILED
                        read()
                    }
                }
            } finally {
                if (attempt == deletes) mutableDeletingId.value = null
            }
        }
    }

    fun dismissDelete() {
        sharingJob?.cancel()
        mutableDeleting.value = null
    }

    fun dismissMessage() {
        mutableMessage.value = null
    }

    private fun gone(viewId: String) {
        mutableMessage.value = ViewsMessage.VIEW_GONE
        removed(viewId)
    }

    private fun removed(viewId: String) {
        listed?.let { list ->
            val left = list.copy(own = list.own.filterNot { it.id == viewId })
            listed = left
            val refreshFailed = (mutableList.value as? ViewListState.Rows)?.refreshFailed ?: false
            mutableList.value = when (val next = ViewListState.next(mutableList.value, Result.success(left))) {
                is ViewListState.Rows -> next.copy(refreshFailed = refreshFailed)
                else -> next
            }
        }
        read()
    }

    private fun read() {
        readJob?.cancel()
        readJob = scope.launch {
            val result = call { server, token -> views(server, token) }
            result.onSuccess { listed = it }
            mutableList.value = ViewListState.next(mutableList.value, result)
            mutableRefreshing.value = false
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
        // A session that ended inside the call has already emptied the list and cancelled this job.
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun Result<*>.failure(): ViewFailure? = exceptionOrNull()?.let(ViewFailure::of)
}
