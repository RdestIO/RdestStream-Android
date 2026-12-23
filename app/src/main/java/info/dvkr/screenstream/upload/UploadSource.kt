package info.dvkr.screenstream.upload

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.RecordingFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/** The file could not be read: gone, unreadable, or shorter than asked. */
internal class UploadSourceException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The bytes of one recording. [currentSize], [read] and [sha256] throw [UploadSourceException] only (and cancellation). */
internal interface UploadSource {
    /** The size the provider reports now; `null` when the file is gone. Throws when the provider cannot tell. */
    suspend fun currentSize(): Long?

    /** Exactly [length] bytes from [offset]. */
    suspend fun read(offset: Long, length: Int): ByteArray

    /** SHA-256 of the whole file in lowercase hex. */
    suspend fun sha256(): String

    /** `null` when the duration cannot be read. */
    suspend fun durationMs(): Long?
}

internal class SafUploadSource(private val context: Context, private val documentUri: Uri) : UploadSource {

    private companion object {
        const val HASH_BUFFER_BYTES = 1 shl 20
    }

    /**
     * A query without a size proves nothing: a deleted tree document can be refused with IllegalArgumentException
     * ("Failed to determine if … is child of …") or answer no row, a dead provider process gives a null cursor, a
     * revoked grant throws SecurityException. Then `null` only when the folder listing succeeds without the document.
     */
    override suspend fun currentSize(): Long? = withContext(Dispatchers.IO) {
        var failure: Exception? = null
        val size = try {
            context.contentResolver.query(documentUri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)
                ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        } catch (cause: Exception) {
            XLog.w(getLog("currentSize", "${cause.message}"))
            failure = cause
            null
        }
        when {
            size != null -> size
            listedInFolder() == false -> null
            else -> throw UploadSourceException("currentSize: ${failure?.message ?: "no size from the provider"}", failure)
        }
    }

    /** Whether the recordings folder lists the document; `null` when the folder cannot be listed either. */
    private fun listedInFolder(): Boolean? = try {
        val documentId = DocumentsContract.getDocumentId(documentUri)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(documentUri, DocumentsContract.getTreeDocumentId(documentUri))
        context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use {
            var listed = false
            while (listed.not() && it.moveToNext()) listed = it.getString(0) == documentId
            listed
        }
    } catch (cause: Exception) {
        XLog.w(getLog("listedInFolder", "${cause.message}"))
        null
    }

    override suspend fun read(offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        fromProvider("read") {
            val descriptor = context.contentResolver.openFileDescriptor(documentUri, "r")
                ?: throw UploadSourceException("read: no descriptor")
            descriptor.use {
                FileInputStream(it.fileDescriptor).use { input ->
                    val channel = input.channel.position(offset)
                    val buffer = ByteBuffer.allocate(length)
                    while (buffer.hasRemaining()) {
                        if (channel.read(buffer) < 0) throw UploadSourceException("read: the file ends before byte ${offset + length}")
                    }
                    buffer.array()
                }
            }
        }
    }

    override suspend fun sha256(): String = withContext(Dispatchers.IO) {
        fromProvider("sha256") {
            val input = context.contentResolver.openInputStream(documentUri) ?: throw UploadSourceException("sha256: no stream")
            val digest = MessageDigest.getInstance("SHA-256")
            input.use {
                val buffer = ByteArray(HASH_BUFFER_BYTES)
                while (true) {
                    ensureActive()
                    val count = it.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            digest.digest().toHexString()
        }
    }

    override suspend fun durationMs(): Long? = withContext(Dispatchers.IO) { RecordingFolder.durationMs(context, documentUri.toString()) }

    /** A provider failure (file gone, grant revoked, I/O error) becomes [UploadSourceException]; cancellation passes. */
    private inline fun <T> fromProvider(operation: String, block: () -> T): T = try {
        block()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: UploadSourceException) {
        throw cause
    } catch (cause: Exception) {
        throw UploadSourceException("$operation: ${cause.message}", cause)
    }
}
