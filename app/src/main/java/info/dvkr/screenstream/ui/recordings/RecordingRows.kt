package info.dvkr.screenstream.ui.recordings

import androidx.compose.runtime.Immutable
import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.recording.RecordingFileName
import info.dvkr.screenstream.upload.ActiveUpload
import info.dvkr.screenstream.upload.UploadFailure
import info.dvkr.screenstream.upload.UploadKey
import info.dvkr.screenstream.upload.UploadRecords
import info.dvkr.screenstream.upload.UploadStatus
import java.time.LocalDateTime

/** Upload state of one file for the paired stream (spec 6.6). */
@Immutable
internal sealed interface FileUploadState {
    data object NotSent : FileUploadState
    data object Queued : FileUploadState
    data class Uploading(val fraction: Float) : FileUploadState
    data object Sent : FileUploadState
    data class Failed(val failure: UploadFailure, val detail: String) : FileUploadState
}

/** One line of the Recordings screen. [durationMs] is `null` until read, or when it cannot be read. */
@Immutable
internal data class RecordingRow(val file: RecordingFile, val start: LocalDateTime, val durationMs: Long?, val state: FileUploadState)

internal object RecordingRowsBuilder {

    /** The key of [durations]: a file replaced under the same name has another size, so its duration is read again. */
    fun durationKey(file: RecordingFile): String = "${file.name}:${file.sizeBytes}"

    /**
     * Newest first; files of the same second by name, descending. Without [streamId] (unpaired, or its id not known yet)
     * every file is [FileUploadState.NotSent]: the state belongs to the pair (file, stream).
     */
    fun build(
        files: List<RecordingFile>,
        records: UploadRecords,
        streamId: String?,
        active: ActiveUpload?,
        durations: Map<String, Long>
    ): List<RecordingRow> = files
        .mapNotNull { file ->
            val start = RecordingFileName.parse(file.name) ?: return@mapNotNull null
            RecordingRow(file, start, durations[durationKey(file)], stateOf(file, records, streamId, active))
        }
        .sortedWith(compareByDescending<RecordingRow> { it.start }.thenByDescending { it.file.name })

    private fun stateOf(file: RecordingFile, records: UploadRecords, streamId: String?, active: ActiveUpload?): FileUploadState {
        if (streamId.isNullOrBlank()) return FileUploadState.NotSent
        val key = UploadKey(streamId, file.name, file.sizeBytes)
        val record = records.find(key) ?: return FileUploadState.NotSent
        return when (record.status) {
            UploadStatus.QUEUED ->
                if (active?.key == key) FileUploadState.Uploading(fraction(active.sentBytes, record.sizeBytes)) else FileUploadState.Queued

            UploadStatus.SENT -> FileUploadState.Sent
            UploadStatus.FAILED -> FileUploadState.Failed(record.failure ?: UploadFailure.UNEXPECTED, record.failureDetail)
        }
    }

    private fun fraction(sentBytes: Long, sizeBytes: Long): Float =
        if (sizeBytes <= 0L) 0F else (sentBytes.toDouble() / sizeBytes).toFloat().coerceIn(0F, 1F)
}
