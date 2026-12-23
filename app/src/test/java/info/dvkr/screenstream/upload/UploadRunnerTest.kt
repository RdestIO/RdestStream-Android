package info.dvkr.screenstream.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UploadRunnerTest {

    private fun record(name: String, status: UploadStatus = UploadStatus.QUEUED, streamId: String = "s1", sizeBytes: Long = 100) =
        UploadRecord(streamId, name, sizeBytes, "content://folder/$name", UploadOrigin.MANUAL, status, sequence = 1)

    @Test fun theRemainingCountIsTheStreamsOtherQueuedFiles() {
        val current = record("a.mp4")
        val records = listOf(
            current,
            record("b.mp4"),
            record("c.mp4", status = UploadStatus.SENT),
            record("d.mp4", status = UploadStatus.FAILED),
            record("e.mp4", streamId = "s2"),
        )
        assertEquals(ProgressNotice("a.mp4", 0.25f, 1), ProgressNotice.of(current, 25, records))
    }

    @Test fun theFractionStaysWithinTheFile() {
        val current = record("a.mp4", sizeBytes = 200)
        assertEquals(0f, ProgressNotice.of(current, -1, listOf(current)).fraction)
        assertEquals(0.5f, ProgressNotice.of(current, 100, listOf(current)).fraction)
        assertEquals(1f, ProgressNotice.of(current, 300, listOf(current)).fraction)
        assertEquals(0f, ProgressNotice.of(record("empty.mp4", sizeBytes = 0), 0, emptyList()).fraction)
    }

    @Test fun aRefusedForegroundIsHandedToTheFallback() = runBlocking {
        val refusal = IllegalStateException("Background start not allowed")
        var refusedWith: Exception? = null
        assertFalse(tryForeground(setForeground = { throw refusal }, onRefused = { refusedWith = it }))
        assertSame(refusal, refusedWith)
    }

    @Test fun anAcceptedForegroundNeedsNoFallback() = runBlocking {
        var refusedWith: Exception? = null
        assertTrue(tryForeground(setForeground = {}, onRefused = { refusedWith = it }))
        assertNull(refusedWith)
    }

    @Test fun aStopWhileGoingForegroundPassesThrough() = runBlocking {
        val stop = CancellationException("Work stopped")
        var refusedWith: Exception? = null
        val thrown = runCatching { tryForeground(setForeground = { throw stop }, onRefused = { refusedWith = it }) }.exceptionOrNull()
        assertSame(stop, thrown)
        assertNull(refusedWith)
    }

    /** A [ProgressPoster] whose notifications are the notices' file names and fractions, with a clock the test sets. */
    private class Posts(
        builds: (ProgressNotice) -> String? = { "${it.fileName} ${it.fraction}" },
        goesForeground: suspend (String) -> Unit = {},
    ) {
        var nowMs = 0L
        val foreground = mutableListOf<String>()
        val shown = mutableListOf<String>()
        val refused = mutableListOf<Exception>()
        val poster = ProgressPoster(
            intervalMs = 1_000,
            now = { nowMs },
            build = builds,
            goForeground = { goesForeground(it); foreground += it },
            show = { shown += it },
            onRefused = { refused += it }
        )
    }

    private fun notice(fileName: String, fraction: Float = 0f) = ProgressNotice(fileName, fraction, remaining = 0)

    @Test fun theFirstPostPutsTheRunInTheForeground() = runBlocking {
        val posts = Posts()
        posts.poster.fileStarted(notice("a.mp4"))
        assertEquals(listOf("a.mp4 0.0"), posts.foreground)
        assertEquals(emptyList(), posts.shown)
    }

    @Test fun aRefusedForegroundShowsAPlainNotificationAndPostingGoesOn() = runBlocking {
        val posts = Posts(goesForeground = { throw IllegalStateException("Background start not allowed") })
        posts.poster.fileStarted(notice("a.mp4"))
        posts.nowMs = 1_000
        posts.poster.tick(notice("a.mp4", 0.5f))
        assertEquals(listOf("a.mp4 0.0", "a.mp4 0.5"), posts.shown)
        assertEquals(1, posts.refused.size)
        assertEquals(emptyList(), posts.foreground)
    }

    @Test fun aFailedBuildLeavesTheForegroundToTheNextPost() = runBlocking {
        var builds = 0
        val posts = Posts(builds = { if (builds++ == 0) null else it.fileName })
        posts.poster.fileStarted(notice("a.mp4"))
        assertEquals(emptyList(), posts.foreground)
        posts.nowMs = 1_000
        posts.poster.tick(notice("a.mp4"))
        assertEquals(listOf("a.mp4"), posts.foreground)
        assertEquals(emptyList(), posts.shown)
    }

    @Test fun aFileStartIsShownAtOnceOnlyASecondAfterTheLastPost() = runBlocking {
        val posts = Posts()
        posts.poster.fileStarted(notice("a.mp4"))
        posts.nowMs = 999
        posts.poster.fileStarted(notice("b.mp4"))
        assertEquals(emptyList(), posts.shown)
        posts.nowMs = 1_000
        posts.poster.fileStarted(notice("c.mp4"))
        assertEquals(listOf("c.mp4 0.0"), posts.shown)
    }

    @Test fun anUnchangedNoticeIsNotPostedAgain() = runBlocking {
        val posts = Posts()
        posts.poster.fileStarted(notice("a.mp4"))
        posts.nowMs = 1_000
        posts.poster.tick(notice("a.mp4"))
        posts.nowMs = 2_000
        posts.poster.tick(notice("a.mp4", 0.01f))
        assertEquals(listOf("a.mp4 0.01"), posts.shown)
    }

    @Test fun aStopWhileTheFirstPostGoesForegroundPassesThrough() = runBlocking {
        val stop = CancellationException("Work stopped")
        val posts = Posts(goesForeground = { throw stop })
        assertSame(stop, runCatching { posts.poster.fileStarted(notice("a.mp4")) }.exceptionOrNull())
        assertEquals(emptyList(), posts.shown)
        assertEquals(emptyList(), posts.refused)
    }
}
