package info.dvkr.screenstream.recording.internal

import android.os.Handler
import android.os.HandlerThread
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.RecordingError
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** The writer thread's queue: FIFO, one task at a time. */
internal interface WriterLoop {
    fun post(task: Runnable): Boolean
    fun postAtFront(task: Runnable): Boolean
    fun postDelayed(task: Runnable, delayMs: Long): Boolean
    fun remove(task: Runnable)

    /** Runs every task already due, then ends the thread; delayed tasks not yet due are dropped, later posts refused. */
    fun quitSafely()
}

internal class HandlerWriterLoop : WriterLoop {
    private val thread = HandlerThread("RecordingWriter").apply { start() }
    private val handler = Handler(thread.looper)

    override fun post(task: Runnable): Boolean = handler.post(task)
    override fun postAtFront(task: Runnable): Boolean = handler.postAtFrontOfQueue(task)
    override fun postDelayed(task: Runnable, delayMs: Long): Boolean = handler.postDelayed(task, delayMs)
    override fun remove(task: Runnable) = handler.removeCallbacks(task)
    override fun quitSafely() {
        thread.quitSafely()
    }
}

/**
 * Runs [SegmentRouter] on one writer thread. Encoder threads only queue copied samples and the caller's closes are queued behind them,
 * so a slow storage write never stalls an encoder or the caller. The samples a stall queues are bounded by [maxQueuedBytes]: past it
 * every later sample is dropped, [onOverflow] is called at once, and the files are closed as soon as the stalled call returns.
 */
internal class SegmentWriter<F : Any>(
    factory: SegmentFactory<F>,
    audioExpected: Boolean,
    listener: SegmentRouter.Listener,
    private val onOverflow: () -> Unit,
    private val loop: WriterLoop = HandlerWriterLoop(),
    private val maxQueuedBytes: Long = MAX_QUEUED_BYTES,
) : EngineWriter<F> {

    internal companion object {
        // About a minute of 8.4 Mb/s video: a stalled card, not a slow write.
        internal const val MAX_QUEUED_BYTES: Long = 64L * 1024 * 1024
    }

    private val router = SegmentRouter(factory, audioExpected, listener)
    private val queuedBytes = AtomicLong()

    // The video and the audio thread can cross the bound together; one of them reports it.
    private val overflowed = AtomicBoolean()

    private val spaceCheck = object : Runnable {
        override fun run() {
            router.checkSpace()
            if (router.failed.not()) loop.postDelayed(this, FreeSpace.CHECK_INTERVAL_MS)
        }
    }

    init {
        loop.postDelayed(spaceCheck, FreeSpace.CHECK_INTERVAL_MS)
    }

    override fun openInput(target: SegmentTarget<F>) {
        if (loop.post { router.openInput(target) }.not()) runCatching { target.discard() }
    }

    override fun onVideoFormat(format: F) {
        loop.post { router.onVideoFormat(format) }
    }

    override fun onAudioFormat(format: F) {
        loop.post { router.onAudioFormat(format) }
    }

    override fun onVideo(sample: EncodedSample) {
        enqueue(sample) { router.onVideo(it) }
    }

    override fun onAudio(sample: EncodedSample) {
        enqueue(sample) { router.onAudio(it) }
    }

    override fun onAudioEnded() {
        loop.post { router.onAudioEnded() }
    }

    /**
     * Finalizes the input's files after every sample queued so far; returns at once. A file that cannot be finalized ends the
     * recording with WRITE.
     */
    override fun closeInput() {
        loop.post {
            if (router.closeInput()) XLog.i(getLog("closeInput", "Input closed"))
            else {
                XLog.e(getLog("closeInput", "A file could not be finalized"))
                router.abort(RecordingError.WRITE)
            }
        }
    }

    override fun discard(target: SegmentTarget<F>) {
        if (loop.post { discardQuietly(target) }.not()) discardQuietly(target)
    }

    /**
     * Finalizes the input's files after everything queued so far, then ends the thread; returns at once. [onFinalized] gets, from the
     * writer thread, null or the error that ended a file. Called once.
     */
    override fun finish(onFinalized: (RecordingError?) -> Unit) {
        loop.remove(spaceCheck)
        val posted = loop.post {
            val closed = router.closeInput()
            val result = router.failure ?: if (closed) null else RecordingError.WRITE
            XLog.i(getLog("finish", "Files finalized: ${result ?: "ok"}"))
            onFinalized(result)
        }
        loop.quitSafely()
        if (posted.not()) {
            XLog.e(getLog("finish", "Writer already gone"))
            onFinalized(RecordingError.WRITE)
        }
    }

    private inline fun enqueue(sample: EncodedSample, crossinline block: (EncodedSample) -> Unit) {
        if (overflowed.get()) return
        val size = sample.size.toLong()
        if (queuedBytes.addAndGet(size) > maxQueuedBytes) {
            if (overflowed.compareAndSet(false, true).not()) return
            XLog.e(getLog("enqueue", "Writer queue over ${maxQueuedBytes / (1024 * 1024)} MB: storage stalled"))
            loop.postAtFront { router.abort(RecordingError.WRITE) }
            onOverflow()
            return
        }
        loop.post {
            queuedBytes.addAndGet(-size)
            block(sample)
        }
    }

    private fun discardQuietly(target: SegmentTarget<F>) {
        runCatching { target.discard() }.onFailure { XLog.w(getLog("discard", "${target.name}: ${it.message}")) }
    }
}
