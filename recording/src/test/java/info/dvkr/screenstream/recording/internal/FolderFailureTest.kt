package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.RecordingError
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.fail

class FolderFailureTest {

    private fun throwing(cause: Exception): () -> Unit = { throw cause }

    private fun access(openRoot: () -> Unit, query: () -> RootQuery): FolderAccess = FolderFailure.access(grantHeld = true, openRoot, query)

    @Test
    fun noGrantIsGrantLostWithoutAskingTheProvider() =
        assertEquals(FolderAccess.GRANT_LOST, FolderFailure.access(grantHeld = false, openRoot = { fail("opened") }) { fail("queried") })

    // A folder that is there costs the start one provider call, the open that also gives the free space.
    @Test
    fun aRootThatOpensIsReachableWithoutAQuery() =
        assertEquals(FolderAccess.REACHABLE, access(openRoot = {}) { fail("queried") })

    @Test
    fun aRootThatDoesNotOpenIsAskedAbout() {
        val notOpened = throwing(UnsupportedOperationException("directory"))
        assertEquals(FolderAccess.REACHABLE, access(notOpened) { RootQuery.Row })
        assertEquals(FolderAccess.MISSING, access(notOpened) { RootQuery.NoRow })
    }

    // A document provider answers a query on a document it cannot find with a null cursor (DocumentsProvider.query catches the
    // FileNotFoundException), as it answers for a provider it could not reach.
    @Test
    fun aNullCursorIsReadThroughTheOpensFailure() {
        assertEquals(FolderAccess.MISSING, access(throwing(FileNotFoundException("Missing file for primary:Rec"))) { RootQuery.NullCursor })
        assertEquals(FolderAccess.MISSING, access(throwing(FileNotFoundException("No root for 1234-5678"))) { RootQuery.NullCursor })
        assertEquals(FolderAccess.GRANT_LOST, access(throwing(SecurityException("revoked"))) { RootQuery.NullCursor })
        assertEquals(FolderAccess.UNKNOWN, access(throwing(UnsupportedOperationException("directory"))) { RootQuery.NullCursor })
        assertEquals(FolderAccess.UNKNOWN, access(throwing(IllegalStateException("dead"))) { RootQuery.NullCursor })
    }

    @Test
    fun aQueryThatThrowsSaysWhyItself() {
        val missing = throwing(FileNotFoundException("Missing file for primary:Rec"))
        assertEquals(FolderAccess.GRANT_LOST, access(missing) { RootQuery.Threw(SecurityException("revoked")) })
        assertEquals(FolderAccess.MISSING, access(missing) { RootQuery.Threw(FileNotFoundException()) })
    }

    @Test
    fun anyOtherFailureOfTheQueryIsUnknownAndBlocksNothing() {
        listOf(IllegalArgumentException(), IllegalStateException(), RuntimeException("dead")).forEach {
            assertEquals(FolderAccess.UNKNOWN, access(throwing(FileNotFoundException("Missing file for primary:Rec"))) { RootQuery.Threw(it) }, "$it")
        }
        assertEquals(RecordingError.WRITE, FolderFailure.reason(RecordingError.WRITE, null) { FolderAccess.UNKNOWN })
    }

    @Test
    fun aGoneFolderTurnsAWriteFailureIntoFolderUnavailable() = listOf(FolderAccess.MISSING, FolderAccess.GRANT_LOST)
        .forEach { assertEquals(RecordingError.FOLDER_UNAVAILABLE, FolderFailure.reason(RecordingError.WRITE, IOException("x")) { it }) }

    @Test
    fun aReachableFolderLeavesTheWriteFailureAlone() =
        assertEquals(RecordingError.WRITE, FolderFailure.reason(RecordingError.WRITE, IOException("No space left on device")) { FolderAccess.REACHABLE })

    @Test
    fun aSecurityExceptionIsFolderUnavailableWithoutAskingTheFolder() =
        assertEquals(RecordingError.FOLDER_UNAVAILABLE, FolderFailure.reason(RecordingError.WRITE, SecurityException()) { fail("queried") })

    @Test
    fun otherErrorsAreNeverRewrittenNorDoTheyAskTheFolder() = (RecordingError.entries - RecordingError.WRITE)
        .forEach { assertEquals(it, FolderFailure.reason(it, SecurityException()) { fail("queried") }, "$it") }

    // A card remounted read-only: the provider turns the IOException of createNewFile into IllegalStateException("Failed to touch ...").
    @Test
    fun aFileTheReachableFolderDidNotCreateIsAWriteFailure() {
        val cause = IllegalStateException("Failed to touch /storage/1234-5678/Rec/a.mp4.part")
        val failure = FolderFailure.fileNotCreated("createDocument(a.mp4.part)", cause) { FolderAccess.REACHABLE }
        assertEquals(RecordingError.WRITE, failure.error)
        assertSame(cause, failure.cause)
        assertEquals("createDocument(a.mp4.part): ${cause.message}", failure.message)
        assertEquals(RecordingError.WRITE, FolderFailure.fileNotCreated("openFileDescriptor(a.mp4.part)", null) { FolderAccess.REACHABLE }.error)
        assertEquals(RecordingError.WRITE, FolderFailure.fileNotCreated("createDocument(a.mp4.part)", IOException("EIO")) { FolderAccess.UNKNOWN }.error)
    }

    @Test
    fun aFileTheGoneFolderDidNotCreateIsFolderUnavailable() {
        val missing = FolderFailure.fileNotCreated("createDocument(a.mp4.part)", FileNotFoundException("Missing file for primary:Rec")) { FolderAccess.MISSING }
        assertEquals(RecordingError.FOLDER_UNAVAILABLE, missing.error)
        val nullAnswer = FolderFailure.fileNotCreated("createDocument(a.mp4.part)", null) { FolderAccess.GRANT_LOST }
        assertEquals(RecordingError.FOLDER_UNAVAILABLE, nullAnswer.error)
        assertEquals("createDocument(a.mp4.part) returned null", nullAnswer.message)
        val revoked = FolderFailure.fileNotCreated("createDocument(a.mp4.part)", SecurityException("revoked")) { fail("queried") }
        assertEquals(RecordingError.FOLDER_UNAVAILABLE, revoked.error)
    }
}
