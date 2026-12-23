package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.RecordingError
import java.io.FileNotFoundException

/** The recording folder as a start sees it. UNKNOWN never blocks a start. */
internal enum class FolderAccess { REACHABLE, MISSING, GRANT_LOST, UNKNOWN }

/** The provider's answer to a query on the tree's root document. */
internal sealed interface RootQuery {
    data object Row : RootQuery
    data object NoRow : RootQuery
    data object NullCursor : RootQuery
    data class Threw(val cause: Throwable) : RootQuery
}

internal object FolderFailure {

    /**
     * The grant, then [openRoot] on the tree's root document: a root that opens is reachable, and [query] is asked only when the open
     * throws. A document provider answers a query on a document it cannot find with a null cursor (DocumentsProvider.query catches the
     * FileNotFoundException), the same answer as from a provider it could not reach; the open's failure decides then.
     */
    fun access(grantHeld: Boolean, openRoot: () -> Unit, query: () -> RootQuery): FolderAccess {
        if (grantHeld.not()) return FolderAccess.GRANT_LOST
        val openFailure = try {
            openRoot()
            return FolderAccess.REACHABLE
        } catch (cause: Exception) {
            cause
        }
        return when (val answer = query()) {
            RootQuery.Row -> FolderAccess.REACHABLE
            RootQuery.NoRow -> FolderAccess.MISSING
            RootQuery.NullCursor -> accessAfter(openFailure)
            is RootQuery.Threw -> accessAfter(answer.cause)
        }
    }

    private fun accessAfter(failure: Throwable): FolderAccess = when (failure) {
        is SecurityException -> FolderAccess.GRANT_LOST
        is FileNotFoundException -> FolderAccess.MISSING
        else -> FolderAccess.UNKNOWN
    }

    /** Only WRITE is ever rewritten: to FOLDER_UNAVAILABLE when the folder is gone. */
    fun reason(error: RecordingError, cause: Throwable?, folder: () -> FolderAccess): RecordingError {
        if (error != RecordingError.WRITE) return error
        if (cause is SecurityException) return RecordingError.FOLDER_UNAVAILABLE
        return when (folder()) {
            FolderAccess.MISSING, FolderAccess.GRANT_LOST -> RecordingError.FOLDER_UNAVAILABLE
            FolderAccess.REACHABLE, FolderAccess.UNKNOWN -> RecordingError.WRITE
        }
    }

    /** A file the folder did not create or open at [step] ([cause] null: the provider answered null): WRITE unless the folder is gone. */
    fun fileNotCreated(step: String, cause: Throwable?, folder: () -> FolderAccess): RecordingFailure = RecordingFailure(
        reason(RecordingError.WRITE, cause, folder),
        if (cause == null) "$step returned null" else "$step: ${cause.message}",
        cause
    )
}
