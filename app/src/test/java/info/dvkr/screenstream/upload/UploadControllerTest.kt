package info.dvkr.screenstream.upload

import info.dvkr.screenstream.pairing.PairingSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class UploadControllerTest {

    private val paired = PairingSettings.Data(deviceToken = "t1", streamId = "s1")
    private val halted: (String) -> Boolean = { it == "t1" }
    private val notHalted: (String) -> Boolean = { false }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @Test fun aPairedStreamIsUploadedTo() = assertEquals("s1", paired.uploadStreamId(notHalted))

    @Test fun nothingIsUploadedWithoutATokenOrAStreamId() {
        assertNull(paired.copy(deviceToken = "").uploadStreamId(notHalted))
        assertNull(paired.copy(streamId = "").uploadStreamId(notHalted))
    }

    @Test fun nothingIsUploadedForATokenTheServerRefused() {
        assertNull(paired.uploadStreamId(halted))
        assertEquals("s1", paired.copy(deviceToken = "t2").uploadStreamId(halted))
    }

    @Test fun aKnownStreamIdIsTakenAtOnce() = runBlocking {
        assertEquals("s1", awaitStreamId(MutableStateFlow(paired), "t1", 1.seconds))
    }

    @Test fun aFinishedFileWaitsForTheStreamIdOfItsPairing() = runBlocking {
        val pairing = MutableStateFlow(paired.copy(streamId = ""))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { awaitStreamId(pairing, "t1", 10.seconds) }
        pairing.value = paired
        assertEquals("s1", waiting.await())
    }

    @Test fun noStreamIdInTimeIsNull() = runBlocking {
        assertNull(awaitStreamId(MutableStateFlow(paired.copy(streamId = "")), "t1", 50.milliseconds))
    }

    @Test fun anotherPairingEndsTheWaitWithoutAnId() = runBlocking {
        listOf(PairingSettings.Data(deviceToken = "t2", streamId = "s2"), PairingSettings.Data()).forEach { other ->
            val pairing = MutableStateFlow(paired.copy(streamId = ""))
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { awaitStreamId(pairing, "t1", 10.seconds) }
            pairing.value = other
            assertNull(waiting.await(), "$other")
        }
    }

    private fun record(name: String = "a.mp4", sequence: Long = 1, uploadId: String? = null) =
        UploadRecord("s1", name, 100, "content://folder/$name", UploadOrigin.MANUAL, UploadStatus.QUEUED, sequence, uploadId)

    @Test fun aCancelDeletesTheEntryTheTransferLearnedBeforeIt() {
        val sending = SendingItem()
        sending.taken(record())
        assertNull(sending.learned(record(), "u1"))
        assertEquals(listOf("u1"), sending.cancelled(record(), paired))
    }

    @Test fun anEntryLearnedAfterTheCancelIsHandedOverOnceWithTheCancelsPairing() {
        val sending = SendingItem()
        sending.taken(record())
        assertEquals(emptyList(), sending.cancelled(record(), paired))
        assertEquals(paired, sending.learned(record(), "u1"))
        assertNull(sending.learned(record(), "u1"))
        assertEquals(paired, sending.learned(record(), "u2"))
    }

    @Test fun theStoredEntryIsDeletedByTheCancelOnly() {
        val sending = SendingItem()
        sending.taken(record(uploadId = "u1"))
        assertEquals(listOf("u1"), sending.cancelled(record(uploadId = "u1"), paired))
        assertNull(sending.learned(record(uploadId = "u1"), "u1"))
    }

    @Test fun onlyTheItemBeingSentIsMatched() {
        val sending = SendingItem()
        sending.taken(record())
        sending.learned(record(), "u1")
        assertEquals(emptyList(), sending.cancelled(record("b.mp4"), paired))
        // The same file queued again is another item.
        assertEquals(emptyList(), sending.cancelled(record(sequence = 2), paired))
        assertNull(sending.learned(record(), "u2"))

        sending.cancelled(record(), paired)
        sending.taken(record("b.mp4", sequence = 3))
        assertNull(sending.learned(record(), "u3"))
        assertNull(sending.learned(record("b.mp4", sequence = 3), "u4"))
    }

    @Test fun aQueueCancelHandsOverTheLearnedEntryBeforeARunTakesAnotherItem() = runBlocking {
        val sending = SendingItem()
        val a = record("a.mp4", sequence = 1)
        val b = record("b.mp4", sequence = 2, uploadId = "u2")
        sending.taken(a)
        sending.learned(a, "u1")
        var stored = UploadRecords(listOf(a, b), nextSequence = 3)
        val removed = cancelQueue(paired, sending) { transform ->
            stored = transform(stored)
            // A run sees the queue emptied and takes a file queued meanwhile, before this update returns.
            sending.taken(record("c.mp4", sequence = 3))
        }
        assertEquals(listOf(a to listOf("u1"), b to emptyList<String>()), removed)
        assertEquals(emptyList(), stored.queued("s1"))
    }

    /** Notification 600 and the foreground service a dead process left; removed only while [ForegroundHolds] allows it. */
    private class Leftover {
        var shown = true
        var removals = 0
        val holds = ForegroundHolds(remove = { removals++; shown = false })
    }

    @Test fun aServiceTheSystemRestartsAfterTheFirstRemovalIsRemovedByTheLaterOne() = runBlocking {
        val leftover = Leftover()
        val waits = mutableListOf<Duration>()
        removeLeftoverNowAndLater({ leftover.holds.removeLeftover() }, later = 10.seconds) {
            waits += it
            leftover.shown = true
        }
        assertEquals(listOf(10.seconds), waits)
        assertEquals(2, leftover.removals)
        assertFalse(leftover.shown)
    }

    @Test fun theLaterRemovalLeavesARunsForegroundAlone() = runBlocking {
        val leftover = Leftover()
        removeLeftoverNowAndLater({ leftover.holds.removeLeftover() }, later = 10.seconds) {
            leftover.holds.take()
            leftover.shown = true
        }
        assertEquals(1, leftover.removals)
        assertTrue(leftover.shown)
    }

    private class FakeDelete(vararg failures: Throwable) {
        val failures = ArrayDeque(failures.toList())
        val calls = mutableListOf<String>()
        val sleeps = mutableListOf<Long>()
        var keep = false

        /** [whileWaiting] runs in each wait between attempts. */
        fun deletion(whileWaiting: () -> Unit = {}) = UploadEntryDeletion(
            delete = { id -> calls += id; failures.removeFirstOrNull()?.let { throw it } },
            keep = { keep },
            sleep = { sleeps += it; whileWaiting() }
        )
    }

    @Test fun transientFailuresAreTriedAgainUntilTheEntryIsDeleted() = runBlocking {
        val fake = FakeDelete(UploadApiError.Transient("network: ConnectException"), UploadApiError.Transient("HTTP 502 []"))
        assertEquals(UploadEntryDeletion.Outcome.DELETED, fake.deletion().run("u1"))
        assertEquals(listOf("u1", "u1", "u1"), fake.calls)
        assertEquals(listOf(5_000L, 10_000L), fake.sleeps)
    }

    @Test fun theWaitIsAtLeastTheServersRetryAfter() = runBlocking {
        val fake = FakeDelete(UploadApiError.Transient("HTTP 429 [rate_limited]", retryAfterMs = 60_000))
        assertEquals(UploadEntryDeletion.Outcome.DELETED, fake.deletion().run("u1"))
        assertEquals(listOf(60_000L), fake.sleeps)
    }

    @Test fun theAttemptsAreBounded() = runBlocking {
        val fake = FakeDelete(*Array(20) { UploadApiError.Transient("network: SocketTimeoutException") })
        assertEquals(UploadEntryDeletion.Outcome.NOT_DELETED, fake.deletion().run("u1"))
        assertEquals(6, fake.calls.size)
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L), fake.sleeps)
    }

    @Test fun aMissingEntryCountsAsDeleted() = runBlocking {
        val fake = FakeDelete(UploadApiError.NotFound())
        assertEquals(UploadEntryDeletion.Outcome.GONE, fake.deletion().run("u1"))
        assertEquals(1, fake.calls.size); assertTrue(fake.sleeps.isEmpty())
    }

    @Test fun aFinalAnswerIsNotTriedAgain() = runBlocking {
        listOf(UploadApiError.Unauthorized(), UploadApiError.Rejected(UploadFailure.UNEXPECTED, "HTTP 409 [upload_complete]")).forEach { answer ->
            val fake = FakeDelete(answer)
            assertEquals(UploadEntryDeletion.Outcome.NOT_DELETED, fake.deletion().run("u1"), "$answer")
            assertEquals(1, fake.calls.size, "$answer"); assertTrue(fake.sleeps.isEmpty(), "$answer")
        }
    }

    @Test fun aFileQueuedAgainKeepsItsEntry() = runBlocking {
        val queuedBefore = FakeDelete().apply { keep = true }
        assertEquals(UploadEntryDeletion.Outcome.KEPT, queuedBefore.deletion().run("u1"))
        assertTrue(queuedBefore.calls.isEmpty())

        // Queued again while a failed attempt waits: the re-send resumes the entry, so it is not deleted.
        val queuedMeanwhile = FakeDelete(UploadApiError.Transient("network: ConnectException"))
        assertEquals(UploadEntryDeletion.Outcome.KEPT, queuedMeanwhile.deletion(whileWaiting = { queuedMeanwhile.keep = true }).run("u1"))
        assertEquals(1, queuedMeanwhile.calls.size)
    }

    @Test fun aCancellationFromInsideTheClientIsAFailedAttempt() = runBlocking {
        val fake = FakeDelete(CancellationException("from the HTTP client"))
        assertEquals(UploadEntryDeletion.Outcome.DELETED, fake.deletion().run("u1"))
        assertEquals(2, fake.calls.size); assertEquals(listOf(5_000L), fake.sleeps)
    }

    @Test fun theDeletionStopsWithItsCoroutine() = runBlocking {
        val calls = mutableListOf<String>()
        val deletion = UploadEntryDeletion(
            delete = { id -> calls += id; throw UploadApiError.Transient("network: ConnectException") },
            keep = { false },
            sleep = { delay(it) }
        )
        val job = launch(start = CoroutineStart.UNDISPATCHED) { deletion.run("u1") }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, calls.size)
    }
}
