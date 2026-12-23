package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.RecordingError
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [SegmentWriter] on a real writer thread, with files whose writes and finish can stall for as long as a test holds [Storage] and fail on
 * demand. Nothing here waits on a clock: a stall lasts until the test releases it.
 */
class SegmentWriterTest {

    /** A FIFO writer thread like the HandlerThread's: one task at a time; delayed tasks (the free-space check) are kept, never run. */
    private class ThreadLoop : WriterLoop {
        private val queue = LinkedBlockingDeque<Runnable>()
        private val quit = Runnable {}
        private val delayed: MutableList<Runnable> = Collections.synchronizedList(mutableListOf())

        @Volatile
        private var quitting = false

        val thread: Thread = thread(name = "test-writer", isDaemon = true) {
            while (true) {
                val task = queue.take()
                if (task === quit) break
                task.run()
            }
        }

        override fun post(task: Runnable): Boolean = quitting.not() && queue.offerLast(task)
        override fun postAtFront(task: Runnable): Boolean = quitting.not() && queue.offerFirst(task)
        override fun postDelayed(task: Runnable, delayMs: Long): Boolean = quitting.not() && delayed.add(task)
        override fun remove(task: Runnable) {
            delayed.remove(task)
            queue.remove(task)
        }

        override fun quitSafely() {
            quitting = true
            queue.offerLast(quit)
        }

        /** Waits until every task queued before this call has run. */
        fun drain() {
            val done = CountDownLatch(1)
            assertTrue(queue.offerLast(Runnable { done.countDown() }), "writer already quit")
            assertTrue(done.await(5, TimeUnit.SECONDS), "writer did not drain")
        }

        fun stop() {
            if (quitting.not()) quitSafely()
        }
    }

    /** The storage under every file: [stall] holds the next write or finish until [release]. */
    private class Storage {
        @Volatile
        private var gate: CountDownLatch? = null
        val entered = AtomicInteger()

        @Volatile
        var stalledIn: CountDownLatch = CountDownLatch(1)
            private set

        fun stall() {
            stalledIn = CountDownLatch(1)
            gate = CountDownLatch(1)
        }

        fun release() {
            val held = gate
            gate = null
            held?.countDown()
        }

        fun awaitStalled() = assertTrue(stalledIn.await(5, TimeUnit.SECONDS), "the writer never reached the stalled call")

        fun io() {
            val held = gate ?: return
            entered.incrementAndGet()
            stalledIn.countDown()
            assertTrue(held.await(10, TimeUnit.SECONDS), "a stall the test never released")
        }
    }

    private class FakeTarget(override val name: String, private val storage: Storage, private val log: MutableList<String>) :
        SegmentTarget<String> {
        @Volatile
        var startedWith: String? = null
        val video: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        val threads: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        val finishCalls = AtomicInteger()

        @Volatile
        var discarded = false

        @Volatile
        var failWrites = false

        @Volatile
        var failFinish = false

        override fun availableBytes(): Long? = Long.MAX_VALUE

        override fun start(videoFormat: String, audioFormat: String?) {
            threads += Thread.currentThread().name
            check(startedWith == null)
            startedWith = videoFormat
            log += "start:$name"
        }

        override fun writeVideo(sample: EncodedSample) {
            threads += Thread.currentThread().name
            storage.io()
            if (failWrites) throw IllegalStateException("write failed")
            video += sample.ptsUs
        }

        override fun writeAudio(sample: EncodedSample) = Unit

        override fun finish(): Boolean {
            threads += Thread.currentThread().name
            finishCalls.incrementAndGet()
            storage.io()
            log += "finish:$name"
            return failFinish.not()
        }

        override fun discard() {
            threads += Thread.currentThread().name
            discarded = true
            log += "discard:$name"
        }
    }

    private class Events : SegmentRouter.Listener {
        val failures: MutableList<RecordingError> = Collections.synchronizedList(mutableListOf())
        val segments: MutableList<Int> = Collections.synchronizedList(mutableListOf())
        override fun requestSyncFrame() = Unit
        override fun onSegmentStarted(index: Int) {
            segments += index
        }

        override fun onAudioGivenUp() = Unit
        override fun onFailed(error: RecordingError) {
            failures += error
        }
    }

    private class Finalized {
        val results: MutableList<RecordingError?> = Collections.synchronizedList(mutableListOf())
        val threads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val done = CountDownLatch(1)
        val callback: (RecordingError?) -> Unit = { error ->
            results += error
            threads += Thread.currentThread().name
            done.countDown()
        }

        fun await() = assertTrue(done.await(5, TimeUnit.SECONDS), "the writer never reported the end")
    }

    private val storage = Storage()
    private val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val events = Events()
    private val overflows = AtomicInteger()
    private val loop = ThreadLoop()
    private var created = 0
    private val factory = SegmentFactory<String> { target("rotate${++created}") }

    private fun target(name: String) = FakeTarget(name, storage, log)

    private fun writer(maxQueuedBytes: Long = 64L * 1024 * 1024) =
        SegmentWriter(
            factory, audioExpected = false, listener = events, onOverflow = { overflows.incrementAndGet() }, loop = loop,
            maxQueuedBytes = maxQueuedBytes
        )

    private fun v(ptsUs: Long, key: Boolean = false, size: Int = 8) = EncodedSample(ByteBuffer.allocate(size), ptsUs, key)

    /** One encoder's input as a module opens it: the file, the format, a key frame and [frames] more. */
    private fun SegmentWriter<String>.input(file: FakeTarget, format: String, firstUs: Long, frames: Int = 1) {
        openInput(file)
        onVideoFormat(format)
        onVideo(v(firstUs, key = true))
        for (i in 1..frames) onVideo(v(firstUs + i))
    }

    @BeforeTest
    fun initLogger() {
        TestLogger.ensureInitialized()
    }

    @AfterTest
    fun shutdown() {
        storage.release()
        loop.stop()
    }

    // rotation (closeInput + openInput) during a stalled write

    @Test
    fun aRotationDuringAStalledWriteGoesOnIntoTheNextFileAndFinalizesTheOldOneWhenTheStallEnds() {
        val writer = writer()
        val first = target("first")
        val second = target("second")
        writer.input(first, "portrait", firstUs = 0, frames = 1)
        loop.drain()

        storage.stall()
        writer.onVideo(v(2))
        storage.awaitStalled()
        writer.onVideo(v(3))
        // The module thread's part of a rotation: neither call waits for the stalled write.
        writer.closeInput()
        writer.input(second, "landscape", firstUs = 10, frames = 2)

        assertEquals(0, first.finishCalls.get())
        assertNull(second.startedWith)
        assertTrue(events.failures.isEmpty())

        storage.release()
        loop.drain()

        assertEquals(listOf(0L, 1L, 2L, 3L), first.video)
        assertEquals(1, first.finishCalls.get())
        assertEquals("landscape", second.startedWith)
        assertEquals(listOf(10L, 11L, 12L), second.video)
        assertEquals(0, second.finishCalls.get())
        assertEquals(listOf("start:first", "finish:first", "start:second"), log)
        assertEquals(listOf(0, 1), events.segments)
        assertTrue(events.failures.isEmpty())
    }

    @Test
    fun severalRotationsDuringOneStallKeepTheFileOrderAndFinalizeEachFileOnce() {
        val writer = writer()
        val files = (1..4).map { target("file$it") }
        writer.input(files[0], "f1", firstUs = 0)
        loop.drain()

        storage.stall()
        writer.onVideo(v(5))
        storage.awaitStalled()
        files.drop(1).forEachIndexed { i, file ->
            writer.closeInput()
            writer.input(file, "f${i + 2}", firstUs = (i + 1) * 100L, frames = 2)
        }
        assertTrue(log.none { it.startsWith("finish:") })

        storage.release()
        loop.drain()

        assertEquals(
            listOf("start:file1", "finish:file1", "start:file2", "finish:file2", "start:file3", "finish:file3", "start:file4"),
            log
        )
        assertEquals(listOf(1, 1, 1, 0), files.map { it.finishCalls.get() })
        assertEquals(listOf(0L, 1L, 5L), files[0].video)
        assertEquals(listOf(100L, 101L, 102L), files[1].video)
        assertEquals(listOf(200L, 201L, 202L), files[2].video)
        assertEquals(listOf(300L, 301L, 302L), files[3].video)
        assertTrue(events.failures.isEmpty())
    }

    // the bound on what a stall queues

    @Test
    fun theQueueIsBoundedAt64MegabytesOfSamplesByDefault() {
        assertEquals(64L * 1024 * 1024, SegmentWriter.MAX_QUEUED_BYTES)
    }

    @Test
    fun anOverflowIsReportedAtOnceWhileTheStallLastsAndTheFilesAreClosedWhenItEnds() {
        val writer = writer(maxQueuedBytes = 100)
        val first = target("first")
        val second = target("second")
        writer.input(first, "f", firstUs = 0)
        loop.drain()

        storage.stall()
        writer.onVideo(v(2, size = 40))
        storage.awaitStalled()
        writer.onVideo(v(3, size = 40))
        writer.onVideo(v(4, size = 40))
        writer.onVideo(v(5, size = 40))     // 120 queued bytes: over the bound
        writer.onVideo(v(6, size = 8))      // dropped as well, though it would fit
        assertEquals(1, overflows.get(), "the overflow is reported from the enqueueing thread, while the writer is still stalled")
        assertEquals(0, first.finishCalls.get())
        assertTrue(events.failures.isEmpty(), "the router reports only once the files are closed")

        storage.release()
        loop.drain()
        writer.closeInput()
        writer.openInput(second)
        writer.onVideoFormat("f")
        writer.onVideo(v(10, key = true))
        loop.drain()

        assertEquals(listOf(RecordingError.WRITE), events.failures)
        assertEquals(1, overflows.get())
        assertEquals(listOf(0L, 1L, 2L), first.video)
        assertEquals(1, first.finishCalls.get())
        assertTrue(second.discarded)
        assertNull(second.startedWith)
    }

    @Test
    fun theOverflowIsReportedOnceWhenTheVideoAndAudioThreadsCrossTheBoundTogether() {
        repeat(50) { round ->
            val loop = ThreadLoop()
            val storage = Storage()
            val events = Events()
            val overflows = AtomicInteger()
            val files: MutableList<String> = Collections.synchronizedList(mutableListOf())
            val writer = SegmentWriter(
                SegmentFactory<String> { FakeTarget("rotate", storage, files) }, audioExpected = false, listener = events,
                onOverflow = { overflows.incrementAndGet() }, loop = loop, maxQueuedBytes = 1_000
            )
            writer.input(FakeTarget("first", storage, files), "f", firstUs = 0)
            loop.drain()
            storage.stall()
            writer.onVideo(v(2))
            storage.awaitStalled()

            val go = CountDownLatch(1)
            val video = thread { go.await(); repeat(200) { writer.onVideo(v(10L + it)) } }
            val audio = thread { go.await(); repeat(200) { writer.onAudio(v(10L + it)) } }
            go.countDown()
            video.join(5_000)
            audio.join(5_000)
            assertEquals(1, overflows.get(), "round $round")

            storage.release()
            loop.drain()
            loop.stop()
            assertEquals(listOf(RecordingError.WRITE), events.failures, "round $round")
        }
    }

    // a real I/O error

    @Test
    fun aFileThatCannotBeFinalizedAtARotationEndsTheRecordingWithWriteOnceAndNoLaterFileStarts() {
        val writer = writer()
        val first = target("first").apply { failFinish = true }
        val second = target("second")
        val third = target("third")
        writer.input(first, "f", firstUs = 0)
        loop.drain()

        storage.stall()
        writer.onVideo(v(2))
        storage.awaitStalled()
        writer.closeInput()
        writer.input(second, "f", firstUs = 10)
        writer.closeInput()
        writer.input(third, "f", firstUs = 20)
        storage.release()
        loop.drain()

        assertEquals(listOf(RecordingError.WRITE), events.failures)
        assertEquals(1, first.finishCalls.get())
        assertTrue(second.discarded && third.discarded)
        assertNull(second.startedWith)
        assertNull(third.startedWith)
    }

    @Test
    fun aWriteThatFailsEndsTheRecordingWithWriteOnceClosesTheFileAndNoLaterFileStarts() {
        val writer = writer()
        val first = target("first")
        val second = target("second")
        writer.input(first, "f", firstUs = 0)
        loop.drain()

        first.failWrites = true
        writer.onVideo(v(2))
        writer.onVideo(v(3))
        writer.closeInput()
        writer.input(second, "f", firstUs = 10)
        loop.drain()

        assertEquals(listOf(RecordingError.WRITE), events.failures)
        assertEquals(1, first.finishCalls.get())
        assertTrue(second.discarded)
        assertNull(second.startedWith)
    }

    // stop (finish)

    @Test
    fun aStallARotationAndAStopTogetherFinalizeBothFilesInOrderAndReportOnce() {
        val writer = writer()
        val first = target("first")
        val second = target("second")
        writer.input(first, "portrait", firstUs = 0)
        loop.drain()

        storage.stall()
        writer.onVideo(v(2))
        storage.awaitStalled()
        writer.closeInput()
        writer.input(second, "landscape", firstUs = 10, frames = 2)
        val finalized = Finalized()
        writer.finish(finalized.callback)
        assertTrue(finalized.results.isEmpty())
        assertEquals(listOf("start:first"), log)

        storage.release()
        finalized.await()
        loop.thread.join(5_000)

        assertEquals(listOf("start:first", "finish:first", "start:second", "finish:second"), log)
        assertEquals(listOf<RecordingError?>(null), finalized.results)
        assertEquals(listOf(0L, 1L, 2L), first.video)
        assertEquals(listOf(10L, 11L, 12L), second.video)
        assertEquals(listOf(1, 1), listOf(first.finishCalls.get(), second.finishCalls.get()))
        assertTrue(events.failures.isEmpty())
        assertFalse(loop.thread.isAlive)
    }

    @Test
    fun aFileThatNeverStartedIsDiscardedOnTheWriterThreadBeforeTheEnd() {
        val writer = writer()
        val unused = target("unused")
        writer.discard(unused)
        val finalized = Finalized()
        writer.finish(finalized.callback)
        finalized.await()

        assertTrue(unused.discarded)
        assertEquals(setOf("test-writer"), unused.threads)
        assertEquals(listOf("discard:unused"), log)
    }

    @Test
    fun aStopDuringAStallReturnsAtOnceAndReportsTheEndOnlyOnceTheFileIsFinal() {
        val writer = writer()
        val first = target("first")
        writer.input(first, "f", firstUs = 0)
        loop.drain()

        storage.stall()
        writer.onVideo(v(2))
        storage.awaitStalled()
        val finalized = Finalized()
        writer.finish(finalized.callback)

        assertTrue(finalized.results.isEmpty())
        assertEquals(0, first.finishCalls.get())
        assertTrue(loop.thread.isAlive)

        storage.release()
        finalized.await()
        loop.thread.join(5_000)

        assertEquals(listOf<RecordingError?>(null), finalized.results)
        assertEquals(listOf("test-writer"), finalized.threads)
        assertEquals(listOf(0L, 1L, 2L), first.video)
        assertEquals(1, first.finishCalls.get())
        assertFalse(loop.thread.isAlive, "the writer thread ends after the last file")
        assertTrue(events.failures.isEmpty())
    }

    @Test
    fun aStopWhoseFileCannotBeFinalizedReportsWrite() {
        val writer = writer()
        writer.input(target("first").apply { failFinish = true }, "f", firstUs = 0)
        val finalized = Finalized()
        writer.finish(finalized.callback)
        finalized.await()
        assertEquals(listOf<RecordingError?>(RecordingError.WRITE), finalized.results)
    }

    @Test
    fun aWriteThatFailsWhileAStopDrainsTheQueueIsTheStopsOutcome() {
        val writer = writer()
        val first = target("first")
        writer.input(first, "f", firstUs = 0)
        loop.drain()

        storage.stall()
        writer.onVideo(v(2))
        storage.awaitStalled()
        first.failWrites = true
        writer.onVideo(v(3))
        val finalized = Finalized()
        writer.finish(finalized.callback)
        storage.release()
        finalized.await()

        assertEquals(listOf<RecordingError?>(RecordingError.WRITE), finalized.results)
        assertEquals(1, first.finishCalls.get())
    }

    @Test
    fun aStopAfterTheQueueOverflowedReportsWrite() {
        val writer = writer(maxQueuedBytes = 50)
        writer.input(target("first"), "f", firstUs = 0)
        loop.drain()

        storage.stall()
        writer.onVideo(v(2, size = 40))
        storage.awaitStalled()
        writer.onVideo(v(3, size = 40))
        writer.onVideo(v(4, size = 40))
        val finalized = Finalized()
        writer.finish(finalized.callback)
        storage.release()
        finalized.await()

        assertEquals(listOf<RecordingError?>(RecordingError.WRITE), finalized.results)
    }

    @Test
    fun oneWriterThreadServesEveryFileAndEndsWithTheStop() {
        val writer = writer()
        val files = (1..5).map { target("file$it") }
        files.forEachIndexed { i, file ->
            if (i > 0) writer.closeInput()
            writer.input(file, "f$i", firstUs = i * 100L)
        }
        val finalized = Finalized()
        writer.finish(finalized.callback)
        finalized.await()
        loop.thread.join(5_000)

        assertEquals(setOf("test-writer"), files.flatMap { it.threads }.toSet())
        assertEquals(listOf(1, 1, 1, 1, 1), files.map { it.finishCalls.get() })
        assertFalse(loop.thread.isAlive)
    }
}
