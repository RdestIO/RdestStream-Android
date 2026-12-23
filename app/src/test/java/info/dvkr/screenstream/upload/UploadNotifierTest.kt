package info.dvkr.screenstream.upload

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UploadNotifierTest {

    private fun record(
        name: String,
        status: UploadStatus = UploadStatus.FAILED,
        streamId: String = "s1",
        failure: UploadFailure? = UploadFailure.TOO_LARGE,
        detail: String = "HTTP 413 [file_too_large]",
    ) = UploadRecord(
        streamId, name, 100, "content://folder/$name", UploadOrigin.MANUAL, status, sequence = 1,
        failure = failure.takeIf { status == UploadStatus.FAILED }, failureDetail = detail.takeIf { status == UploadStatus.FAILED }.orEmpty()
    )

    @Test fun onlyThePairedStreamsFailedRecordsCount() {
        val records = UploadRecords(
            listOf(
                record("a.mp4"),
                record("b.mp4", status = UploadStatus.QUEUED),
                record("c.mp4", status = UploadStatus.SENT),
                record("d.mp4", streamId = "s2"),
                record("e.mp4", failure = UploadFailure.INVALID_MEDIA),
            )
        )
        assertEquals(listOf("a.mp4", "e.mp4"), records.failedOf("s1").map { it.fileName })
        assertEquals(emptyList(), records.failedOf(null))
    }

    @Test fun noFailedFileIsNoNotice() = assertEquals(FailureNotice.None, FailureNotice.of(emptyList()))

    @Test fun oneFailedFileIsNamedWithItsReason() = assertEquals(
        FailureNotice.Single("a.mp4", UploadFailure.TOO_LARGE, "HTTP 413 [file_too_large]"),
        FailureNotice.of(listOf(record("a.mp4")))
    )

    @Test fun aFailedRecordWithoutAReasonIsUnexpected() = assertEquals(
        FailureNotice.Single("a.mp4", UploadFailure.UNEXPECTED, ""),
        FailureNotice.of(listOf(record("a.mp4", failure = null, detail = "")))
    )

    @Test fun twoOrMoreFailedFilesAreCounted() {
        assertEquals(FailureNotice.Count(2), FailureNotice.of(listOf(record("a.mp4"), record("b.mp4"))))
        assertEquals(FailureNotice.Count(3), FailureNotice.of(listOf(record("a.mp4"), record("b.mp4"), record("c.mp4"))))
    }

    /** [ForegroundHolds] whose removals are counted. */
    private class Removals {
        var count = 0
        val holds = ForegroundHolds(remove = { count++ })
    }

    @Test fun whatNoRunHoldsIsRemoved() {
        val removals = Removals()
        assertTrue(removals.holds.removeLeftover())
        assertEquals(1, removals.count)
    }

    @Test fun aRunThatAskedForTheForegroundKeepsServiceAndNotification() {
        val removals = Removals()
        removals.holds.take()
        assertFalse(removals.holds.removeLeftover())
        assertEquals(0, removals.count)
    }

    @Test fun theLeftoverIsRemovedOnceEveryRunHasEnded() {
        val removals = Removals()
        val first = removals.holds.take()
        val second = removals.holds.take()
        first.release()
        assertFalse(removals.holds.removeLeftover())
        second.release()
        assertTrue(removals.holds.removeLeftover())
        assertEquals(1, removals.count)
    }

    @Test fun aSecondReleaseDoesNotEndAnotherRunsHold() {
        val removals = Removals()
        val ended = removals.holds.take()
        removals.holds.take()
        ended.release()
        ended.release()
        assertFalse(removals.holds.removeLeftover())
        assertEquals(0, removals.count)
    }

    /** Whether this thread waits for a monitor within [timeoutMs]; `false` when it ends first. */
    private fun Thread.blocksWithin(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            when (state) {
                Thread.State.BLOCKED -> return true
                Thread.State.TERMINATED -> return false
                else -> Thread.yield()
            }
        }
        return false
    }

    @Test fun aRunAskingForTheForegroundWaitsForARemovalUnderWay() {
        val removing = CountDownLatch(1)
        val finishRemoval = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val holds = ForegroundHolds(remove = { events += "removal begins"; removing.countDown(); finishRemoval.await(); events += "removal ends" })
        val remover = thread(isDaemon = true) { holds.removeLeftover() }
        assertTrue(removing.await(5, TimeUnit.SECONDS))
        val run = thread(isDaemon = true) { holds.take(); events += "held" }
        val waited = run.blocksWithin(5_000)
        finishRemoval.countDown()
        remover.join(5_000); run.join(5_000)
        assertTrue(waited, "the run took its hold during the removal")
        assertFalse(remover.isAlive); assertFalse(run.isAlive)
        assertEquals(listOf("removal begins", "removal ends", "held"), events)
    }

    @Test fun theStoppedServiceIsWorkManagersForegroundService() {
        val service = Class.forName(UploadNotifier.FOREGROUND_SERVICE, false, javaClass.classLoader)
        assertTrue(android.app.Service::class.java.isAssignableFrom(service))
    }
}
