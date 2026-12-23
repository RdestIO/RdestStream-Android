package info.dvkr.screenstream.upload

import info.dvkr.screenstream.common.settings.UploadMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UploadQueueTest {

    private fun rec(seq: Long, origin: UploadOrigin, status: UploadStatus = UploadStatus.QUEUED) =
        UploadRecord("s1", "f$seq.mp4", 1, "u$seq", origin, status, seq)
    private fun cond(mode: UploadMode = UploadMode.AUTO_UNMETERED, unmetered: Boolean = true, streaming: Boolean = false) = UploadConditions(mode, unmetered, streaming)
    private fun next(vararg r: UploadRecord, c: UploadConditions = cond()) = UploadQueue.next(r.toList(), c)?.sequence

    @Test fun theOldestEligibleGoesFirst() = assertEquals(2L, next(rec(3, UploadOrigin.MANUAL), rec(2, UploadOrigin.MANUAL)))
    @Test fun manualItemsGoOnAnyNetworkAndDuringAStream() = assertEquals(1L, next(rec(1, UploadOrigin.MANUAL), c = cond(UploadMode.MANUAL, unmetered = false, streaming = true)))
    @Test fun automaticItemsWaitForAnUnmeteredNetworkInWifiMode() { assertNull(next(rec(1, UploadOrigin.AUTO), c = cond(unmetered = false))); assertEquals(1L, next(rec(1, UploadOrigin.AUTO))) }
    @Test fun automaticItemsGoOnAnyNetworkInAnyNetworkMode() = assertEquals(1L, next(rec(1, UploadOrigin.AUTO), c = cond(UploadMode.AUTO_ANY, unmetered = false)))
    @Test fun automaticItemsPauseWhileStreaming() = assertNull(next(rec(1, UploadOrigin.AUTO), c = cond(UploadMode.AUTO_ANY, streaming = true)))
    @Test fun automaticItemsDoNothingInManualMode() = assertNull(next(rec(1, UploadOrigin.AUTO), c = cond(UploadMode.MANUAL)))
    @Test fun aWaitingAutomaticItemDoesNotHoldBackALaterManualOne() = assertEquals(2L, next(rec(1, UploadOrigin.AUTO), rec(2, UploadOrigin.MANUAL), c = cond(unmetered = false)))
    @Test fun onlyQueuedItemsAreCandidates() = assertNull(next(rec(1, UploadOrigin.MANUAL, UploadStatus.SENT), rec(2, UploadOrigin.MANUAL, UploadStatus.FAILED)))
    @Test fun requiredNetwork() {
        fun req(r: List<UploadRecord>, mode: UploadMode, streaming: Boolean = false) = UploadQueue.requiredNetwork(r, mode, streaming)
        assertEquals(RequiredNetwork.NONE, req(emptyList(), UploadMode.AUTO_ANY))
        assertEquals(RequiredNetwork.ANY, req(listOf(rec(1, UploadOrigin.MANUAL)), UploadMode.MANUAL, streaming = true))
        assertEquals(RequiredNetwork.UNMETERED, req(listOf(rec(1, UploadOrigin.AUTO)), UploadMode.AUTO_UNMETERED))
        assertEquals(RequiredNetwork.ANY, req(listOf(rec(1, UploadOrigin.AUTO)), UploadMode.AUTO_ANY))
        assertEquals(RequiredNetwork.NONE, req(listOf(rec(1, UploadOrigin.AUTO)), UploadMode.AUTO_ANY, streaming = true))
        assertEquals(RequiredNetwork.NONE, req(listOf(rec(1, UploadOrigin.AUTO)), UploadMode.MANUAL))
        assertEquals(RequiredNetwork.ANY, req(listOf(rec(1, UploadOrigin.AUTO), rec(2, UploadOrigin.MANUAL)), UploadMode.AUTO_UNMETERED))
    }
    @Test fun requiredNetworkIgnoresSentAndFailedRecords() = assertEquals(
        RequiredNetwork.NONE,
        UploadQueue.requiredNetwork(listOf(rec(1, UploadOrigin.MANUAL, UploadStatus.SENT), rec(2, UploadOrigin.AUTO, UploadStatus.FAILED)), UploadMode.AUTO_ANY, streaming = false)
    )
}
