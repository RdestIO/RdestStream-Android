package info.dvkr.screenstream.update

import androidx.compose.runtime.Immutable
import info.dvkr.screenstream.common.update.ChangelogEntry

/**
 * The "what changes if I update" dialog as one state, next to [AppUpdateState] and rendered the same
 * way. [Hidden] is also "the dialog is closed", so the UI needs no second flag of its own.
 *
 * The notes are fetched when the dialog opens rather than with the update check: they are only ever
 * read on purpose, and an update check that runs by itself every 24 h should not pull text nobody
 * asked to see.
 */
@Immutable
internal sealed interface ChangelogState {

    /** No dialog on screen. */
    data object Hidden : ChangelogState

    /** `GET /api/v1/app/changelog` is in flight. */
    data object Loading : ChangelogState

    /**
     * [entries] are already filtered to versions newer than the installed one and ordered newest
     * first. An EMPTY list is a real answer, not a failure: the server publishes notes, but none of
     * them is newer than what this device runs.
     */
    data class Loaded(val entries: List<ChangelogEntry>) : ChangelogState

    /**
     * [reason] is [AppUpdateError.NotAvailable] when this server publishes no notes at all, including
     * every server older than the endpoint. The UI says so plainly instead of calling it an error.
     */
    data class Failed(val reason: AppUpdateError) : ChangelogState
}
