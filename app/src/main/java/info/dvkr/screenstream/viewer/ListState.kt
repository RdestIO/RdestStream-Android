package info.dvkr.screenstream.viewer

internal sealed interface ListState {
    data object Loading : ListState

    data object Empty : ListState

    data object Failed : ListState

    /** [refreshFailed]: the last read failed and [rows] are from an earlier one. */
    data class Rows(val rows: List<StreamRow>, val refreshFailed: Boolean) : ListState

    companion object {
        fun next(previous: ListState, result: Result<List<StreamRow>>): ListState = result.fold(
            onSuccess = { rows -> if (rows.isEmpty()) Empty else Rows(rows, refreshFailed = false) },
            onFailure = { if (previous is Rows) previous.copy(refreshFailed = true) else Failed }
        )
    }
}
