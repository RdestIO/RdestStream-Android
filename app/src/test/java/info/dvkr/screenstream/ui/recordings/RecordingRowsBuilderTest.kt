package info.dvkr.screenstream.ui.recordings

import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.upload.ActiveUpload
import info.dvkr.screenstream.upload.UploadFailure
import info.dvkr.screenstream.upload.UploadKey
import info.dvkr.screenstream.upload.UploadOrigin
import info.dvkr.screenstream.upload.UploadRecords
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecordingRowsBuilderTest {

    private val a = RecordingFile("RdestStream_20261206_215803.mp4", "content://t/d/a", 600L)
    private val a2 = RecordingFile("RdestStream_20261206_215803_2.mp4", "content://t/d/a2", 650L)
    private val b = RecordingFile("RdestStream_20261206_220803.mp4", "content://t/d/b", 700L)
    private fun build(records: UploadRecords = UploadRecords(), stream: String? = "s1", active: ActiveUpload? = null, files: List<RecordingFile> = listOf(a, b)) =
        RecordingRowsBuilder.build(files, records, stream, active, mapOf("${a.name}:600" to 61_000L))
    private fun state(rows: List<RecordingRow>, f: RecordingFile) = rows.single { it.file == f }.state

    @Test fun newestFirstIncludingSameSecondSuffixes() = assertEquals(listOf(b, a2, a), build(files = listOf(a, a2, b)).map { it.file })

    @Test fun aFileWithoutARecordIsNotSent() = assertEquals(FileUploadState.NotSent, state(build(), a))

    @Test fun stateFollowsTheRecordOfThisStreamAndSizeOnly() {
        val r = UploadRecords().enqueue("s2", listOf(a), UploadOrigin.MANUAL).enqueue("s1", listOf(a.copy(sizeBytes = 601)), UploadOrigin.MANUAL)
        assertEquals(FileUploadState.NotSent, state(build(r), a))
    }

    @Test fun queuedSentAndFailed() {
        val r = UploadRecords().enqueue("s1", listOf(a, b), UploadOrigin.MANUAL).failed(UploadKey("s1", b.name, 700), UploadFailure.SERVER_FULL, "insufficient_storage")
        assertEquals(FileUploadState.Queued, state(build(r), a)); assertEquals(FileUploadState.Failed(UploadFailure.SERVER_FULL, "insufficient_storage"), state(build(r), b))
        assertEquals(FileUploadState.Sent, state(build(r.sent(r.find(UploadKey("s1", a.name, 600))!!)), a))
    }

    @Test fun theActiveItemShowsProgress() {
        val r = UploadRecords().enqueue("s1", listOf(a), UploadOrigin.MANUAL)
        assertEquals(FileUploadState.Uploading(0.5f), state(build(r, active = ActiveUpload(UploadKey("s1", a.name, 600), 300)), a))
    }

    @Test fun unpairedShowsNoUploadState() = assertEquals(FileUploadState.NotSent, state(build(UploadRecords().enqueue("s1", listOf(a), UploadOrigin.MANUAL), stream = null), a))

    @Test fun startAndDurationAreFilledIn() {
        val row = build().single { it.file == a }; assertEquals(LocalDateTime.of(2026, 12, 6, 21, 58, 3), row.start); assertEquals(61_000L, row.durationMs)
        assertNull(build().single { it.file == b }.durationMs)
    }
}
