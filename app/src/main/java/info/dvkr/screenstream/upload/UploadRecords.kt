package info.dvkr.screenstream.upload

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import info.dvkr.screenstream.recording.RecordingFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Identity of one upload: the stream it belongs to and the file as the phone sees it. */
internal data class UploadKey(val streamId: String, val fileName: String, val sizeBytes: Long)

/** Stable per (stream, file), computed and never stored. Survives unpairing and pairing the same stream again. */
internal fun UploadKey.clientId(): String =
    UUID.nameUUIDFromBytes("rdest-upload:$streamId:$fileName:$sizeBytes".toByteArray(Charsets.UTF_8)).toString()

@Serializable
internal enum class UploadStatus { QUEUED, SENT, FAILED }

@Serializable
internal enum class UploadOrigin { MANUAL, AUTO }

@Serializable
internal data class UploadRecord(
    val streamId: String,
    val fileName: String,
    val sizeBytes: Long,
    val documentUri: String,
    val origin: UploadOrigin,
    val status: UploadStatus,
    val sequence: Long,
    val uploadId: String? = null,
    val chunkMaxBytes: Long = 0,
    val receivedBytes: Long = 0,
    val failure: UploadFailure? = null,
    val failureDetail: String = "",
) {
    val key: UploadKey get() = UploadKey(streamId, fileName, sizeBytes)
}

/** Persistent upload state. Every transition returns a new value; late callers never resurrect a cancelled item. */
@Serializable
internal data class UploadRecords(val records: List<UploadRecord> = emptyList(), val nextSequence: Long = 1) {

    fun find(key: UploadKey): UploadRecord? = records.firstOrNull { it.key == key }

    fun forStream(streamId: String): List<UploadRecord> = records.filter { it.streamId == streamId }

    fun queued(streamId: String): List<UploadRecord> =
        records.filter { it.streamId == streamId && it.status == UploadStatus.QUEUED }.sortedBy { it.sequence }

    /**
     * New files and failed ones become queued with a fresh sequence; sent items stay as they are. A queued item keeps its
     * place, except that a manual enqueue makes an automatic one manual (it then goes on any network and during a stream).
     */
    fun enqueue(streamId: String, files: List<RecordingFile>, origin: UploadOrigin): UploadRecords {
        var next = nextSequence
        val result = records.toMutableList()
        for (file in files) {
            val key = UploadKey(streamId, file.name, file.sizeBytes)
            val index = result.indexOfFirst { it.key == key }
            val existing = result.getOrNull(index)
            if (existing != null && existing.status == UploadStatus.QUEUED && origin == UploadOrigin.MANUAL) {
                result[index] = existing.copy(origin = UploadOrigin.MANUAL)
            }
            if (existing != null && existing.status != UploadStatus.FAILED) continue
            val record = (existing ?: UploadRecord(streamId, file.name, file.sizeBytes, file.uri, origin, UploadStatus.QUEUED, next))
                .copy(documentUri = file.uri, origin = origin, status = UploadStatus.QUEUED, sequence = next, failure = null, failureDetail = "")
            next++
            if (existing == null) result += record else result[index] = record
        }
        return copy(records = result, nextSequence = next)
    }

    fun cancel(key: UploadKey): UploadRecords =
        if (find(key)?.status == UploadStatus.QUEUED) copy(records = records.filterNot { it.key == key }) else this

    fun cancelAllQueued(streamId: String): UploadRecords =
        copy(records = records.filterNot { it.streamId == streamId && it.status == UploadStatus.QUEUED })

    fun progress(key: UploadKey, uploadId: String?, chunkMaxBytes: Long, receivedBytes: Long): UploadRecords =
        updateQueued(key) { it.copy(uploadId = uploadId, chunkMaxBytes = chunkMaxBytes, receivedBytes = receivedBytes) }

    /** Recorded even when the item was cancelled meanwhile: the server has the file. */
    fun sent(record: UploadRecord): UploadRecords {
        val done = record.copy(status = UploadStatus.SENT, failure = null, failureDetail = "", receivedBytes = record.sizeBytes)
        val index = records.indexOfFirst { it.key == record.key }
        return copy(records = if (index < 0) records + done else records.toMutableList().also { it[index] = done })
    }

    /**
     * A file changed or deleted during its upload ([UploadFailure.FILE_CHANGED]) leaves no record: there is nothing to
     * retry, and a resized file is listed again as not sent.
     */
    fun failed(key: UploadKey, failure: UploadFailure, detail: String): UploadRecords =
        if (failure == UploadFailure.FILE_CHANGED) cancel(key) else updateQueued(key) { it.failedWith(failure, detail) }

    fun failAllQueued(streamId: String, failure: UploadFailure): UploadRecords =
        copy(records = records.map { if (it.streamId == streamId && it.status == UploadStatus.QUEUED) it.failedWith(failure, "") else it })

    fun dropAutoQueued(): UploadRecords =
        copy(records = records.filterNot { it.status == UploadStatus.QUEUED && it.origin == UploadOrigin.AUTO })

    fun keepOnlySent(): UploadRecords = copy(records = records.filter { it.status == UploadStatus.SENT })

    /**
     * After a successful listing of the recordings folder: [streamId]'s failed and sent items whose file (name and size)
     * is not in [listed] go. Queued items stay, they upload from their URIs; so do other streams' items.
     */
    fun dropUnlisted(streamId: String, listed: List<RecordingFile>): UploadRecords {
        val present = listed.mapTo(HashSet()) { it.name to it.sizeBytes }
        val kept = records.filterNot { it.streamId == streamId && it.status != UploadStatus.QUEUED && (it.fileName to it.sizeBytes) !in present }
        return if (kept.size == records.size) this else copy(records = kept)
    }

    private fun updateQueued(key: UploadKey, change: (UploadRecord) -> UploadRecord): UploadRecords {
        val index = records.indexOfFirst { it.key == key && it.status == UploadStatus.QUEUED }
        if (index < 0) return this
        return copy(records = records.toMutableList().also { it[index] = change(it[index]) })
    }

    private fun UploadRecord.failedWith(failure: UploadFailure, detail: String): UploadRecord {
        // The server deleted its entry for these: nothing left to resume.
        val entryGone = failure == UploadFailure.CHECKSUM_MISMATCH || failure == UploadFailure.INVALID_MEDIA
        val base = if (entryGone) copy(uploadId = null, chunkMaxBytes = 0, receivedBytes = 0) else this
        return base.copy(status = UploadStatus.FAILED, failure = failure, failureDetail = detail)
    }
}

internal object UploadRecordsSerializer : Serializer<UploadRecords> {
    val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override val defaultValue: UploadRecords = UploadRecords()

    override suspend fun readFrom(input: InputStream): UploadRecords = try {
        json.decodeFromString<UploadRecords>(input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable upload records", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("Unreadable upload records", e)
    }

    override suspend fun writeTo(t: UploadRecords, output: OutputStream) {
        output.write(json.encodeToString(UploadRecords.serializer(), t).encodeToByteArray())
    }
}
