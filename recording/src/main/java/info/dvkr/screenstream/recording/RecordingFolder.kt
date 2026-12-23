package info.dvkr.screenstream.recording

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.internal.FolderAccess
import info.dvkr.screenstream.recording.internal.FolderFailure
import info.dvkr.screenstream.recording.internal.RootQuery

public object RecordingFolder {

    public sealed interface Probe {
        public data object Ok : Probe
        public data object NotWritable : Probe
        public data object NotSeekable : Probe
        public data object PermissionMissing : Probe
    }

    private val PROBE_BYTES = byteArrayOf(0x52, 0x44, 0x53, 0x54)

    /** Create a test document in the tree, open it "rw", check lseek works, delete it. Blocking; call off the main thread. */
    public fun probe(context: Context, treeUri: Uri): Probe {
        if (hasPersistedPermission(context, treeUri).not()) return Probe.PermissionMissing
        val resolver = context.contentResolver
        val document = try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
            DocumentsContract.createDocument(resolver, parent, "application/octet-stream", "RdestStream_probe_${System.currentTimeMillis()}.tmp")
        } catch (cause: SecurityException) {
            XLog.w(getLog("probe", "createDocument: ${cause.message}"))
            return Probe.PermissionMissing
        } catch (cause: Exception) {
            XLog.w(getLog("probe", "createDocument: ${cause.message}"))
            return Probe.NotWritable
        } ?: return Probe.NotWritable

        try {
            val descriptor = try {
                resolver.openFileDescriptor(document, "rw")
            } catch (cause: Exception) {
                XLog.w(getLog("probe", "openFileDescriptor: ${cause.message}"))
                null
            } ?: return Probe.NotWritable

            descriptor.use {
                val fd = it.fileDescriptor
                val written = try {
                    Os.write(fd, PROBE_BYTES, 0, PROBE_BYTES.size)
                } catch (cause: ErrnoException) {
                    XLog.w(getLog("probe", "write: ${cause.message}"))
                    return Probe.NotWritable
                }
                if (written != PROBE_BYTES.size) return Probe.NotWritable
                // MediaMuxer seeks back to patch box sizes; a pipe (some cloud providers) cannot.
                try {
                    if (Os.lseek(fd, 0, OsConstants.SEEK_SET) != 0L) return Probe.NotSeekable
                    if (Os.lseek(fd, 0, OsConstants.SEEK_END) != PROBE_BYTES.size.toLong()) return Probe.NotSeekable
                } catch (cause: ErrnoException) {
                    XLog.w(getLog("probe", "lseek: ${cause.message}"))
                    return Probe.NotSeekable
                }
            }
            return Probe.Ok
        } finally {
            runCatching { DocumentsContract.deleteDocument(resolver, document) }
                .onFailure { XLog.w(getLog("probe", "deleteDocument: ${it.message}")) }
        }
    }

    public fun hasPersistedPermission(context: Context, treeUri: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any { it.uri == treeUri && it.isWritePermission }

    /**
     * The grant, then [openRoot] on the tree's root document; the provider is asked about the root only when that open throws
     * ([FolderFailure.access]). Blocking; never throws.
     */
    internal fun access(
        context: Context,
        treeUri: Uri,
        openRoot: (root: Uri) -> Unit = { root -> context.contentResolver.openFileDescriptor(root, "r")?.close() }
    ): FolderAccess = try {
        FolderFailure.access(
            grantHeld = hasPersistedPermission(context, treeUri),
            openRoot = {
                runCatching { openRoot(rootDocument(treeUri)) }
                    .onFailure { XLog.w(getLog("access", "Root open: ${it.javaClass.name}: ${it.message}")) }
                    .getOrThrow()
            },
            query = { rootQuery(context.contentResolver, treeUri) }
        )
    } catch (cause: Exception) {
        XLog.w(getLog("access", "${cause.javaClass.name}: ${cause.message}"))
        FolderAccess.UNKNOWN
    }

    private fun rootDocument(treeUri: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))

    private fun rootQuery(resolver: ContentResolver, treeUri: Uri): RootQuery {
        val answer = try {
            resolver.query(rootDocument(treeUri), arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { if (it.moveToFirst()) RootQuery.Row else RootQuery.NoRow }
                ?: RootQuery.NullCursor
        } catch (cause: Exception) {
            RootQuery.Threw(cause)
        }
        if (answer != RootQuery.Row) XLog.w(getLog("rootQuery", "$answer"))
        return answer
    }

    public fun displayName(context: Context, treeUri: Uri): String? = try {
        val document = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        context.contentResolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    } catch (cause: Exception) {
        XLog.w(getLog("displayName", "${cause.message}"))
        null
    }

    /** Finished recordings in the folder, in no particular order. `null` without a grant or when the provider fails. Blocking. */
    public fun list(context: Context, treeUri: Uri): List<RecordingFile>? {
        if (hasPersistedPermission(context, treeUri).not()) return null
        return try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            val cursor = context.contentResolver.query(children, projection, null, null, null) ?: return null
            cursor.use {
                val files = ArrayList<RecordingFile>()
                while (it.moveToNext()) {
                    if (it.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val name = it.getString(1) ?: continue
                    if (RecordingFileName.parse(name) == null || it.isNull(2)) continue
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, it.getString(0))
                    files += RecordingFile(name, uri.toString(), it.getLong(2))
                }
                files
            }
        } catch (cause: Exception) {
            XLog.w(getLog("list", "${cause.message}"))
            null
        }
    }

    /** Duration of the recording in milliseconds, `null` when it cannot be read. Blocking. */
    public fun durationMs(context: Context, fileUri: String): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.parse(fileUri))
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } catch (cause: Exception) {
            XLog.w(getLog("durationMs", "${cause.message}"))
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Same projection as [list] for a single document; `null` when it is not a finished recording or cannot be read. */
    internal fun describe(resolver: ContentResolver, documentUri: Uri): RecordingFile? = try {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE)
        resolver.query(documentUri, projection, null, null, null)?.use {
            if (!it.moveToFirst() || it.isNull(1)) return@use null
            val name = it.getString(0) ?: return@use null
            if (RecordingFileName.parse(name) == null) null else RecordingFile(name, documentUri.toString(), it.getLong(1))
        }
    } catch (cause: Exception) {
        XLog.w(getLog("describe", "${cause.message}"))
        null
    }
}
