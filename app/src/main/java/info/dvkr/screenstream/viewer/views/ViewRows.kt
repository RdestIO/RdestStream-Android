package info.dvkr.screenstream.viewer.views

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** The Preview tab's two lists. */
internal enum class PreviewSegment {
    STREAMS, VIEWS;

    companion object {
        fun of(viewsSelected: Boolean): PreviewSegment = if (viewsSelected) VIEWS else STREAMS

        fun listPolls(tabVisible: Boolean, segment: PreviewSegment): Boolean = tabVisible && segment == STREAMS

        /** [listPolls] while [segment] is known; null until the settings are read. */
        fun listPolls(tabVisible: Flow<Boolean>, segment: Flow<PreviewSegment?>): Flow<Boolean> =
            combine(tabVisible, segment) { visible, current -> current != null && listPolls(visible, current) }.distinctUntilChanged()
    }
}

internal sealed interface ViewRow {
    data class Own(val id: String, val name: String, val streams: Int) : ViewRow

    data object SharedHeader : ViewRow

    data class Shared(val id: String, val name: String, val streams: Int, val owner: String) : ViewRow
}

internal object ViewRows {

    /** The user's views in the server's order, then the shared ones under their header. A repeated id is shown once, where it comes first. */
    fun build(list: ViewList): List<ViewRow> {
        val seen = HashSet<String>()
        val own = list.own.filter { seen.add(it.id) }.map { ViewRow.Own(it.id, it.name, it.streamCount) }
        val shared = list.shared.filter { seen.add(it.id) }.map { ViewRow.Shared(it.id, it.name, it.streamCount, it.ownerName) }
        return if (shared.isEmpty()) own else own + ViewRow.SharedHeader + shared
    }
}

internal sealed interface ViewListState {
    data object Loading : ViewListState

    data object Empty : ViewListState

    data object Failed : ViewListState

    /** [refreshFailed]: the last read failed and [rows] are from an earlier one. */
    data class Rows(val rows: List<ViewRow>, val refreshFailed: Boolean) : ViewListState

    companion object {
        fun next(previous: ViewListState, result: Result<ViewList>): ViewListState = result.fold(
            onSuccess = { list -> ViewRows.build(list).let { rows -> if (rows.isEmpty()) Empty else Rows(rows, refreshFailed = false) } },
            onFailure = { if (previous is Rows) previous.copy(refreshFailed = true) else Failed }
        )
    }
}

/** What deleting a view also ends. [unknown]: the sharing could not be read. */
internal data class DeleteWarning(val teams: List<String>, val published: Boolean, val unknown: Boolean) {
    companion object {
        fun of(sharing: Result<ViewSharing>): DeleteWarning = sharing.fold(
            onSuccess = { DeleteWarning(it.teams, it.published, unknown = false) },
            onFailure = { DeleteWarning(emptyList(), published = false, unknown = true) }
        )
    }
}
