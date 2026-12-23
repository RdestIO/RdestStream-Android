package info.dvkr.screenstream.upload

import info.dvkr.screenstream.recording.RecordingFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class UploadRecordsTest {

    private val f1 = RecordingFile("RdestStream_20261206_215803.mp4", "content://t/d/1", 600L)
    private val f2 = RecordingFile("RdestStream_20261206_220803.mp4", "content://t/d/2", 700L)
    private fun key(f: RecordingFile, stream: String = "s1") = UploadKey(stream, f.name, f.sizeBytes)
    private fun queued(vararg f: RecordingFile, origin: UploadOrigin = UploadOrigin.MANUAL) = UploadRecords().enqueue("s1", f.toList(), origin)

    @Test fun enqueueAddsQueuedItemsInOrder() {
        val r = queued(f1, f2)
        assertEquals(listOf(1L, 2L), listOf(r.find(key(f1))!!.sequence, r.find(key(f2))!!.sequence)); assertEquals(3L, r.nextSequence)
        assertEquals(UploadStatus.QUEUED, r.find(key(f1))!!.status)
    }

    @Test fun enqueueLeavesSentAloneAndNeverDowngradesAManualItem() {
        val r = queued(f1, f2).let { it.sent(it.find(key(f1))!!) }.enqueue("s1", listOf(f1, f2), UploadOrigin.AUTO)
        assertEquals(UploadStatus.SENT, r.find(key(f1))!!.status)
        with(r.find(key(f2))!!) { assertEquals(UploadOrigin.MANUAL, origin); assertEquals(2L, sequence) }
        assertEquals(3L, r.nextSequence)
    }

    @Test fun aManualSendUpgradesAnAutomaticItemInPlace() {
        val r = queued(f1, origin = UploadOrigin.AUTO).progress(key(f1), "u1", 8, 8).enqueue("s1", listOf(f1), UploadOrigin.MANUAL)
        with(r.find(key(f1))!!) {
            assertEquals(UploadStatus.QUEUED, status); assertEquals(UploadOrigin.MANUAL, origin); assertEquals(1L, sequence)
            assertEquals("u1", uploadId); assertEquals(8L, receivedBytes)
        }
        assertEquals(2L, r.nextSequence)
    }

    @Test fun aRetryRequeuesAsGivenAndKeepsAResumableServerEntry() {
        val r = queued(f1, origin = UploadOrigin.AUTO).progress(key(f1), "u1", 8, 8).failed(key(f1), UploadFailure.SERVER_FULL, "insufficient_storage")
            .enqueue("s1", listOf(f1), UploadOrigin.MANUAL)
        with(r.find(key(f1))!!) { assertEquals(UploadStatus.QUEUED, status); assertEquals(UploadOrigin.MANUAL, origin); assertEquals("u1", uploadId); assertEquals(8L, receivedBytes); assertNull(failure); assertEquals(2L, sequence) }
    }

    @Test fun failuresTheServerAlreadyDeletedForgetTheEntry() {
        listOf(UploadFailure.CHECKSUM_MISMATCH, UploadFailure.INVALID_MEDIA).forEach { failure ->
            with(queued(f1).progress(key(f1), "u1", 8, 8).failed(key(f1), failure, "").find(key(f1))!!) { assertNull(uploadId); assertEquals(0L, receivedBytes) }
        }
    }

    @Test fun aFileChangedDuringItsUploadLeavesNoRecord() {
        val r = queued(f1, f2).progress(key(f1), "u1", 8, 8).failed(key(f1), UploadFailure.FILE_CHANGED, "")
        assertNull(r.find(key(f1))); assertEquals(UploadStatus.QUEUED, r.find(key(f2))!!.status)
        val sent = queued(f1).let { it.sent(it.find(key(f1))!!) }
        assertSame(sent, sent.failed(key(f1), UploadFailure.FILE_CHANGED, ""))
    }

    @Test fun aListingDropsTheStreamsFailedAndSentRecordsOfFilesNotInIt() {
        fun file(n: Int) = RecordingFile("RdestStream_20261206_21580$n.mp4", "content://t/d/$n", 100L * n)
        val sentGone = file(1); val failedGone = file(2); val queuedGone = file(3); val sentListed = file(4); val failedListed = file(5); val resized = file(6)
        var r = UploadRecords().enqueue("s1", listOf(sentGone, failedGone, queuedGone, sentListed, failedListed, resized), UploadOrigin.MANUAL)
            .enqueue("s2", listOf(sentGone, failedGone), UploadOrigin.MANUAL)
        listOf(key(sentGone), key(sentListed), key(resized), key(sentGone, "s2")).forEach { k -> r = r.sent(r.find(k)!!) }
        listOf(key(failedGone), key(failedListed), key(failedGone, "s2")).forEach { k -> r = r.failed(k, UploadFailure.TOO_LARGE, "") }
        val listed = listOf(sentListed, failedListed, resized.copy(sizeBytes = resized.sizeBytes + 1))

        val pruned = r.dropUnlisted("s1", listed)
        assertEquals(setOf(key(queuedGone), key(sentListed), key(failedListed), key(sentGone, "s2"), key(failedGone, "s2")), pruned.records.map { it.key }.toSet())
        assertEquals(r.nextSequence, pruned.nextSequence)
    }

    @Test fun aListingWithEveryFileLeavesTheRecordsAsTheyAre() {
        val r = queued(f1, f2).let { it.sent(it.find(key(f1))!!) }.failed(key(f2), UploadFailure.TOO_LARGE, "")
        assertSame(r, r.dropUnlisted("s1", listOf(f1, f2)))
        assertSame(r, r.dropUnlisted("s2", emptyList()))
    }

    @Test fun anotherSizeOrStreamIsAnotherFile() {
        val r = queued(f1); assertNull(r.find(UploadKey("s1", f1.name, 601L))); assertNull(r.find(key(f1, "s2")))
    }

    @Test fun cancelRemovesOnlyAQueuedItem() {
        assertNull(queued(f1).cancel(key(f1)).find(key(f1)))
        assertEquals(UploadStatus.FAILED, queued(f1).failed(key(f1), UploadFailure.TOO_LARGE, "").cancel(key(f1)).find(key(f1))!!.status)
    }

    @Test fun lateProgressDoesNotResurrectACancelledItem() {
        val r = queued(f1).cancel(key(f1)); assertNull(r.progress(key(f1), "u1", 8, 8).find(key(f1))); assertNull(r.failed(key(f1), UploadFailure.TOO_LARGE, "").find(key(f1)))
    }

    @Test fun lateSentIsRecordedEvenAfterCancel() {
        val r = queued(f1); val record = r.find(key(f1))!!; assertEquals(UploadStatus.SENT, r.cancel(key(f1)).sent(record).find(key(f1))!!.status)
    }

    @Test fun modeAndPairingTransitions() {
        val r = queued(f1, origin = UploadOrigin.AUTO).enqueue("s1", listOf(f2), UploadOrigin.MANUAL)
        assertNull(r.dropAutoQueued().find(key(f1))); assertNotNull(r.dropAutoQueued().find(key(f2)))
        val mixed = r.sent(r.find(key(f2))!!)
        assertEquals(listOf(f2.name), mixed.keepOnlySent().records.map { it.fileName })
        assertEquals(UploadFailure.UNSUPPORTED, mixed.failAllQueued("s1", UploadFailure.UNSUPPORTED).find(key(f1))!!.failure)
        assertEquals(emptyList(), mixed.cancelAllQueued("s1").queued("s1"))
    }

    @Test fun clientIdIsStablePerStreamAndFile() {
        assertEquals(key(f1).clientId(), key(f1).clientId()); assertEquals(36, key(f1).clientId().length)
        assertNotEquals(key(f1).clientId(), key(f1, "s2").clientId()); assertNotEquals(key(f1).clientId(), UploadKey("s1", f1.name, 601L).clientId())
    }

    @Test fun recordsSurviveAJsonRoundTrip() {
        val r = queued(f1, f2).progress(key(f1), "u1", 8_388_608, 16).failed(key(f2), UploadFailure.TOO_LARGE, "HTTP 413 [file_too_large]")
        assertEquals(r, UploadRecordsSerializer.json.decodeFromString<UploadRecords>(UploadRecordsSerializer.json.encodeToString(r)))
    }
}
