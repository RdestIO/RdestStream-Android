package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingException
import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.recording.RecordingSession
import info.dvkr.screenstream.recording.RecordingState
import info.dvkr.screenstream.recording.VideoInput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RecordingControllerImplTest {

    private class FakeEngine(val events: EngineEvents) : RecordingEngine {
        override var audio: RecordingAudio = RecordingAudio.ON
        val finishCalls = AtomicInteger()

        /** Opens as finish returns: during a stall, [endStall] can follow at once. */
        val handedOver = CountDownLatch(1)
        var finishResult: RecordingError? = null
        var openVideoError: RecordingError? = null
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** The storage stalls: finish hands the files over and returns; they are final only at [endStall]. */
        @Volatile
        var stalled = false

        @Volatile
        var finishThrows: Throwable? = null

        @Volatile
        var reportsTwice = false

        @Volatile
        private var pending: ((RecordingError?) -> Unit)? = null

        fun endStall() {
            checkNotNull(pending) { "finish was not called during a stall" }.invoke(finishResult)
        }

        override fun openVideo(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean): VideoInput {
            calls += "openVideo"
            val failure = checkNotNull(openVideoError) { "only the failure path is exercised: a Surface needs a device" }
            events.onFailed(failure)
            throw RecordingException(failure, "test")
        }

        override fun closeVideo() {
            calls += "closeVideo"
        }

        override fun setMicMuted(muted: Boolean) {
            calls += "setMicMuted($muted)"
        }

        override fun finish(onFinalized: (RecordingError?) -> Unit) {
            finishCalls.incrementAndGet()
            try {
                finishThrows?.let { throw it }
                if (stalled) pending = onFinalized else onFinalized(finishResult)
                if (reportsTwice) onFinalized(RecordingError.ENCODER)
            } finally {
                handedOver.countDown()
            }
        }
    }

    private class FakeBackend : RecordingBackend {
        override var isSupported: Boolean = true
        var blocker: RecordingError? = null
        var openFailure: RecordingError? = null
        var openThrows: Throwable? = null
        var folderGone = false
        var failDuringOpen: RecordingError? = null
        var openGate: CountDownLatch? = null
        val openEntered = CountDownLatch(1)
        val openCalls = AtomicInteger()
        var mic: Pair<Boolean, Boolean>? = null
        val engines: MutableList<FakeEngine> = Collections.synchronizedList(mutableListOf())

        override fun startBlocker(): RecordingError? = blocker

        override fun open(micAllowed: Boolean, micMuted: Boolean, events: EngineEvents): RecordingEngine {
            openCalls.incrementAndGet()
            mic = micAllowed to micMuted
            openEntered.countDown()
            openGate?.await(5, TimeUnit.SECONDS)
            openFailure?.let { throw RecordingFailure(it, "test") }
            openThrows?.let { throw it }
            val engine = FakeEngine(events)
            engines += engine
            failDuringOpen?.let { events.onFailed(it) }
            return engine
        }

        val refined: MutableList<RecordingError> = Collections.synchronizedList(mutableListOf())
        var refineThrows: Throwable? = null

        val wakeAcquired = AtomicInteger()
        val wakeReleased = AtomicInteger()
        val wakeHeld: Int get() = wakeAcquired.get() - wakeReleased.get()

        override fun keepAwake(): AutoCloseable {
            wakeAcquired.incrementAndGet()
            return AutoCloseable { wakeReleased.incrementAndGet() }
        }

        override fun refineStartError(error: RecordingError, cause: Throwable?): RecordingError {
            refined += error
            refineThrows?.let { throw it }
            return if (error == RecordingError.WRITE && folderGone) RecordingError.FOLDER_UNAVAILABLE else error
        }
    }

    private class Ended {
        val errors: MutableList<RecordingError> = Collections.synchronizedList(mutableListOf())
        val threads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val latch = CountDownLatch(1)
        var action: (() -> Unit)? = null
        val callback: (RecordingError) -> Unit = { error ->
            errors += error
            threads += Thread.currentThread().name
            action?.invoke()
            latch.countDown()
        }

        fun await() = assertTrue(latch.await(5, TimeUnit.SECONDS), "onEnded was not called")
    }

    private val backend = FakeBackend()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "end-test") }
    private val controller = RecordingControllerImpl(backend, elapsedRealtimeMs = { 1_234L }, endExecutor = executor)
    private val ended = Ended()

    private val state: RecordingState get() = controller.state.value

    /** The user's "Abandon" for the save shown now. */
    private fun abandon() = controller.abandonSaving(controller.savingId.value ?: -1L)

    @BeforeTest
    fun initLogger() {
        TestLogger.ensureInitialized()
    }

    @AfterTest
    fun shutdown() {
        executor.shutdownNow()
    }

    /** Runs everything queued on the controller's end thread so far. */
    private fun flushEndThread() {
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun recording(micAllowed: Boolean = true, micMuted: Boolean = false): Pair<RecordingSession, FakeEngine> {
        assertTrue(controller.markStarting())
        val session = assertNotNull(controller.beginSession(micAllowed, micMuted, ended.callback))
        return session to backend.engines.last()
    }

    private fun runInThread(block: () -> Unit): CountDownLatch {
        val done = CountDownLatch(1)
        thread(name = "caller") {
            block()
            done.countDown()
        }
        return done
    }

    // support and blockers

    @Test
    fun startsIdleWithoutAnError() {
        assertEquals(RecordingState.Idle(null), state)
        assertTrue(controller.isSupported)
        assertNull(controller.startBlocker())
    }

    @Test
    fun belowApi26NothingRuns() {
        backend.isSupported = false
        assertFalse(controller.isSupported)
        assertEquals(RecordingError.UNSUPPORTED, controller.startBlocker())
        assertFalse(controller.markStarting())
        assertEquals(RecordingState.Idle(RecordingError.UNSUPPORTED), state)
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(0, backend.openCalls.get())
    }

    @Test
    fun markStartingWithABlockerSetsIdleWithIt() {
        for (blocker in listOf(RecordingError.NO_FOLDER, RecordingError.FOLDER_UNAVAILABLE, RecordingError.NO_SPACE)) {
            backend.blocker = blocker
            assertEquals(blocker, controller.startBlocker())
            assertFalse(controller.markStarting())
            assertEquals(RecordingState.Idle(blocker), state)
        }
    }

    // markStarting / beginSession / abortStarting

    @Test
    fun markStartingFromIdleGoesToStarting() {
        assertTrue(controller.markStarting())
        assertEquals(RecordingState.Starting, state)
    }

    @Test
    fun markStartingFromIdleWithAnOldErrorGoesToStarting() {
        backend.blocker = RecordingError.NO_SPACE
        controller.markStarting()
        backend.blocker = null
        assertTrue(controller.markStarting())
        assertEquals(RecordingState.Starting, state)
    }

    @Test
    fun markStartingOutsideIdleChangesNothing() {
        assertTrue(controller.markStarting())
        backend.blocker = RecordingError.NO_FOLDER
        assertFalse(controller.markStarting())
        assertEquals(RecordingState.Starting, state)

        backend.blocker = null
        controller.beginSession(true, false, ended.callback)
        val recording = state
        backend.blocker = RecordingError.NO_SPACE
        assertFalse(controller.markStarting())
        assertSame(recording, state)
    }

    @Test
    fun beginSessionFromStartingRecords() {
        val (_, engine) = recording(micAllowed = true, micMuted = true)
        assertEquals(true to true, backend.mic)
        assertEquals(RecordingState.Recording(1_234L, 0, RecordingAudio.ON), state)
        assertEquals(0, engine.finishCalls.get())
    }

    @Test
    fun beginSessionReportsTheEnginesAudio() {
        assertTrue(controller.markStarting())
        val session = controller.beginSession(false, false, ended.callback)
        assertNotNull(session)
        backend.engines.last().audio = RecordingAudio.UNAVAILABLE
        backend.engines.last().events.onAudioChanged(RecordingAudio.UNAVAILABLE)
        assertEquals(RecordingAudio.UNAVAILABLE, (state as RecordingState.Recording).audio)
    }

    @Test
    fun beginSessionOutsideStartingReturnsNullAndChangesNothing() {
        backend.blocker = RecordingError.NO_SPACE
        controller.markStarting()
        backend.blocker = null
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.NO_SPACE), state)
        assertEquals(0, backend.openCalls.get())

        recording()
        val recording = state
        assertNull(controller.beginSession(true, false, ended.callback))
        assertSame(recording, state)
        assertEquals(1, backend.openCalls.get())
    }

    @Test
    fun beginSessionWithABlockerEndsStarting() {
        assertTrue(controller.markStarting())
        backend.blocker = RecordingError.FOLDER_UNAVAILABLE
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.FOLDER_UNAVAILABLE), state)
        assertEquals(0, backend.openCalls.get())
    }

    @Test
    fun beginSessionThatCannotOpenTheFirstFileEndsStarting() {
        assertTrue(controller.markStarting())
        backend.openFailure = RecordingError.NO_SPACE
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.NO_SPACE), state)
        flushEndThread()
        assertTrue(ended.errors.isEmpty())
    }

    @Test
    fun aStartThatFailsWithWriteBecauseTheFolderIsGoneEndsAsFolderUnavailable() {
        assertTrue(controller.markStarting())
        backend.openThrows = RuntimeException("test")
        backend.folderGone = true
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.FOLDER_UNAVAILABLE), state)
    }

    @Test
    fun aRealWriteFailureWithTheFolderReachableStaysWrite() {
        assertTrue(controller.markStarting())
        backend.openThrows = RuntimeException("test")
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
    }

    @Test
    fun aFolderFailureReportedByTheFactoryIsNotRewritten() {
        assertTrue(controller.markStarting())
        backend.openFailure = RecordingError.FOLDER_UNAVAILABLE
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.FOLDER_UNAVAILABLE), state)
    }

    // The factory's own WRITE (a file the folder did not create) is checked against the folder like an unexpected failure.
    @Test
    fun aWriteFailureReportedByTheFactoryGoesThroughRefine() {
        assertTrue(controller.markStarting())
        backend.openFailure = RecordingError.WRITE
        backend.folderGone = true
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.FOLDER_UNAVAILABLE), state)
        assertEquals(listOf(RecordingError.WRITE), backend.refined)
    }

    @Test
    fun aFolderCheckThatThrowsLeavesTheStartsOwnError() {
        backend.refineThrows = IllegalStateException("provider died")
        backend.folderGone = true

        assertTrue(controller.markStarting())
        backend.openThrows = RuntimeException("test")
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)

        assertTrue(controller.markStarting())
        backend.openThrows = null
        backend.openFailure = RecordingError.WRITE
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
        assertEquals(listOf(RecordingError.WRITE, RecordingError.WRITE), backend.refined)
    }

    @Test
    fun aSessionThatFailsAfterItStartedKeepsItsError() {
        backend.folderGone = true
        recording()
        backend.engines.last().events.onFailed(RecordingError.WRITE)
        ended.await()
        flushEndThread()
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
        assertEquals(listOf(RecordingError.WRITE), ended.errors)
    }

    @Test
    fun aFailureWhileOpeningMeansNoSessionAndNoOnEnded() {
        assertTrue(controller.markStarting())
        backend.failDuringOpen = RecordingError.ENCODER
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Idle(RecordingError.ENCODER), state)
        assertEquals(1, backend.engines.single().finishCalls.get())
        flushEndThread()
        assertTrue(ended.errors.isEmpty())
    }

    @Test
    fun abortStartingGoesBackToIdleWithTheError() {
        assertTrue(controller.markStarting())
        controller.abortStarting(RecordingError.CAPTURE_LOST)
        assertEquals(RecordingState.Idle(RecordingError.CAPTURE_LOST), state)

        assertTrue(controller.markStarting())
        controller.abortStarting(null)
        assertEquals(RecordingState.Idle(null), state)
    }

    @Test
    fun abortStartingOutsideStartingChangesNothing() {
        controller.abortStarting(RecordingError.CAPTURE_LOST)
        assertEquals(RecordingState.Idle(null), state)
        recording()
        val recording = state
        controller.abortStarting(RecordingError.CAPTURE_LOST)
        assertSame(recording, state)
    }

    @Test
    fun abortWhileTheFirstFileIsOpeningDiscardsTheSession() {
        backend.openGate = CountDownLatch(1)
        assertTrue(controller.markStarting())
        var result: RecordingSession? = null
        val done = runInThread { result = controller.beginSession(true, false, ended.callback) }
        assertTrue(backend.openEntered.await(5, TimeUnit.SECONDS))

        controller.abortStarting(null)
        backend.openGate!!.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))

        assertNull(result)
        assertEquals(RecordingState.Idle(null), state)
        assertEquals(1, backend.engines.single().finishCalls.get())
        flushEndThread()
        assertTrue(ended.errors.isEmpty())
    }

    // stop

    @Test
    fun aUserStopDuringAStallReturnsAtOnceAndStaysStoppingUntilTheFilesAreFinal() {
        val (session, engine) = recording()
        engine.stalled = true
        session.stop(null)
        assertEquals(RecordingState.Stopping, state)
        assertEquals(1, engine.finishCalls.get())

        engine.endStall()
        assertEquals(RecordingState.Idle(null), state)
        flushEndThread()
        assertTrue(ended.errors.isEmpty())
    }

    @Test
    fun aStartWhileTheFilesAreFinalizingIsRefused() {
        val (session, engine) = recording()
        engine.stalled = true
        session.stop(null)

        assertFalse(controller.markStarting())
        assertNull(controller.beginSession(true, false, ended.callback))
        assertEquals(RecordingState.Stopping, state)
        assertEquals(1, backend.openCalls.get())

        engine.endStall()
        assertTrue(controller.markStarting())
    }

    @Test
    fun theWritersResultAtTheEndOfAStopIsTheOutcome() {
        val (session, engine) = recording()
        engine.stalled = true
        engine.finishResult = RecordingError.WRITE
        session.stop(null)
        assertEquals(RecordingState.Stopping, state)

        engine.endStall()
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
    }

    @Test
    fun anEngineThatThrowsOnFinishEndsIdleWithWrite() {
        val (session, engine) = recording()
        engine.finishThrows = IllegalStateException("test")
        session.stop(null)
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
    }

    @Test
    fun anEngineThatReportsTwiceEndsTheSessionOnce() {
        val (session, engine) = recording()
        engine.reportsTwice = true
        session.stop(null)
        assertEquals(RecordingState.Idle(null), state)

        val (_, failing) = recording()
        failing.reportsTwice = true
        failing.events.onFailed(RecordingError.NO_SPACE)
        ended.await()
        flushEndThread()
        assertEquals(listOf(RecordingError.NO_SPACE), ended.errors)
        assertEquals(RecordingState.Idle(RecordingError.NO_SPACE), state)
    }

    @Test
    fun stopAfterCaptureLossKeepsThatError() {
        val (session, _) = recording()
        session.stop(RecordingError.CAPTURE_LOST)
        assertEquals(RecordingState.Idle(RecordingError.CAPTURE_LOST), state)
    }

    @Test
    fun aFileThatCouldNotBeClosedOnStopIsReportedAsWrite() {
        val (session, engine) = recording()
        engine.finishResult = RecordingError.WRITE
        session.stop(null)
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
    }

    @Test
    fun theStopReasonWinsOverAFinalizeError() {
        val (session, engine) = recording()
        engine.finishResult = RecordingError.WRITE
        session.stop(RecordingError.CAPTURE_LOST)
        assertEquals(RecordingState.Idle(RecordingError.CAPTURE_LOST), state)
    }

    @Test
    fun aSecondStopReturnsAtOnceAndFinishesNothing() {
        val (session, engine) = recording()
        engine.stalled = true
        session.stop(null)
        session.stop(RecordingError.CAPTURE_LOST)
        assertEquals(1, engine.finishCalls.get())
        assertEquals(RecordingState.Stopping, state)

        engine.endStall()
        assertEquals(RecordingState.Idle(null), state)
        session.stop(null)
        assertEquals(1, engine.finishCalls.get())
    }

    // the wake lock while the files are finalized

    @Test
    fun aStopHoldsAWakeLockUntilTheFilesAreFinal() {
        val (session, engine) = recording()
        engine.stalled = true
        session.stop(null)
        assertEquals(1, backend.wakeHeld)

        engine.endStall()
        assertEquals(0, backend.wakeHeld)
        assertEquals(1, backend.wakeReleased.get())
    }

    @Test
    fun aFailureTeardownHoldsAWakeLockUntilTheFilesAreFinal() {
        val (_, engine) = recording()
        engine.stalled = true
        engine.events.onFailed(RecordingError.ENCODER)
        assertTrue(engine.handedOver.await(5, TimeUnit.SECONDS))
        flushEndThread()
        assertEquals(1, backend.wakeHeld)

        engine.endStall()
        ended.await()
        flushEndThread()
        assertEquals(0, backend.wakeHeld)
        assertEquals(1, backend.wakeReleased.get())
    }

    @Test
    fun aFinishThatThrowsReleasesTheWakeLock() {
        val (session, engine) = recording()
        engine.finishThrows = IllegalStateException("test")
        session.stop(null)
        assertEquals(0, backend.wakeHeld)
        assertEquals(1, backend.wakeAcquired.get())
    }

    // abandoning the saving (the user's action while Stopping)

    @Test
    fun abandoningAStalledStopEndsIdleWithWriteAtOnceAndFreesTheController() {
        val (session, engine) = recording()
        engine.stalled = true
        session.stop(null)

        abandon()
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
        assertEquals(0, backend.wakeHeld)
        assertTrue(controller.markStarting())
    }

    @Test
    fun abandoningAStopWithACauseKeepsTheCause() {
        val (session, engine) = recording()
        engine.stalled = true
        session.stop(RecordingError.CAPTURE_LOST)
        abandon()
        assertEquals(RecordingState.Idle(RecordingError.CAPTURE_LOST), state)
    }

    @Test
    fun aLateFinalizationOfAnAbandonedSessionChangesNothing() {
        val (old, oldEngine) = recording()
        oldEngine.stalled = true
        old.stop(null)
        abandon()
        recording()
        val newRecording = state

        oldEngine.endStall()
        flushEndThread()
        assertSame(newRecording, state)
        assertEquals(1, backend.wakeAcquired.get())
        assertEquals(1, backend.wakeReleased.get(), "released once, at the abandon")
        assertTrue(ended.errors.isEmpty())
    }

    @Test
    fun filesAnAbandonedSessionFinishesLaterAreNotAnnouncedAndANewSessionsAreOnce() = runBlocking {
        val (old, oldEngine) = recording()
        oldEngine.stalled = true
        val received = async(start = CoroutineStart.UNDISPATCHED) { controller.finishedFiles.take(2).toList() }
        oldEngine.events.onFileFinished(RecordingFile("RdestStream_20261214_100000.mp4", "content://tree/doc/1", 1_000L))
        old.stop(null)
        abandon()
        val (_, newEngine) = recording()

        oldEngine.events.onFileFinished(RecordingFile("RdestStream_20261214_100100.mp4", "content://tree/doc/2", 2_000L))
        oldEngine.endStall()
        newEngine.events.onFileFinished(RecordingFile("RdestStream_20261214_100200.mp4", "content://tree/doc/3", 3_000L))

        assertEquals(listOf(1_000L, 3_000L), withTimeout(5_000) { received.await() }.map { it.sizeBytes })
    }

    @Test
    fun abandoningAFailureTeardownEndsItAndCallsOnEndedOnce() {
        val (_, engine) = recording()
        engine.stalled = true
        engine.events.onFailed(RecordingError.ENCODER)
        assertTrue(engine.handedOver.await(5, TimeUnit.SECONDS))
        flushEndThread()

        abandon()
        ended.await()
        flushEndThread()
        assertEquals(RecordingState.Idle(RecordingError.ENCODER), state)
        assertEquals(listOf(RecordingError.ENCODER), ended.errors)
        assertEquals(0, backend.wakeHeld)

        engine.endStall()
        flushEndThread()
        assertEquals(listOf(RecordingError.ENCODER), ended.errors)
        assertEquals(RecordingState.Idle(RecordingError.ENCODER), state)
    }

    @Test
    fun everySaveHasItsOwnIdOnlyWhileStopping() {
        assertNull(controller.savingId.value)
        val (first, firstEngine) = recording()
        assertNull(controller.savingId.value)
        firstEngine.stalled = true
        first.stop(null)
        val firstId = assertNotNull(controller.savingId.value)
        firstEngine.endStall()
        assertNull(controller.savingId.value)

        val (_, failing) = recording()
        failing.stalled = true
        failing.events.onFailed(RecordingError.ENCODER)
        val secondId = assertNotNull(controller.savingId.value)
        assertTrue(secondId != firstId)
        assertTrue(failing.handedOver.await(5, TimeUnit.SECONDS))
        failing.endStall()
        ended.await()
        flushEndThread()
        assertNull(controller.savingId.value)
    }

    @Test
    fun anAbandonForAnEarlierSaveLeavesTheCurrentOneAlone() {
        val (old, oldEngine) = recording()
        oldEngine.stalled = true
        old.stop(null)
        val oldId = assertNotNull(controller.savingId.value)
        oldEngine.endStall()

        val (current, currentEngine) = recording()
        currentEngine.stalled = true
        current.stop(null)
        controller.abandonSaving(oldId)
        assertEquals(RecordingState.Stopping, state)
        assertEquals(1, backend.wakeHeld)

        abandon()
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
        assertNull(controller.savingId.value)
    }

    @Test
    fun abandonOutsideStoppingDoesNothing() {
        abandon()
        assertEquals(RecordingState.Idle(null), state)

        assertTrue(controller.markStarting())
        abandon()
        assertEquals(RecordingState.Starting, state)

        val session = assertNotNull(controller.beginSession(true, false, ended.callback))
        val recording = state
        abandon()
        assertSame(recording, state)
        assertEquals(0, backend.engines.single().finishCalls.get())

        session.stop(null)
        abandon()
        assertEquals(RecordingState.Idle(null), state)
    }

    // internal failures

    @Test
    fun aFailureEndsTheSessionOnAnInternalThreadAndCallsOnEndedOnce() {
        val (_, engine) = recording()
        engine.events.onFailed(RecordingError.WRITE)
        ended.await()
        flushEndThread()

        assertEquals(listOf(RecordingError.WRITE), ended.errors)
        assertEquals(listOf("end-test"), ended.threads)
        assertEquals(RecordingState.Idle(RecordingError.WRITE), state)
        assertEquals(1, engine.finishCalls.get())

        engine.events.onFailed(RecordingError.NO_SPACE)
        flushEndThread()
        assertEquals(listOf(RecordingError.WRITE), ended.errors)
        assertEquals(1, engine.finishCalls.get())
    }

    @Test
    fun stateIsIdleBeforeOnEndedRuns() {
        val (_, engine) = recording()
        var seen: RecordingState? = null
        ended.action = { seen = controller.state.value }
        engine.events.onFailed(RecordingError.ENCODER)
        ended.await()
        assertEquals(RecordingState.Idle(RecordingError.ENCODER), seen)
    }

    @Test
    fun aFailureDuringAStallKeepsStoppingAndCallsOnEndedOnceTheFilesAreFinal() {
        val (_, engine) = recording()
        engine.stalled = true
        engine.events.onFailed(RecordingError.ENCODER)
        assertTrue(engine.handedOver.await(5, TimeUnit.SECONDS))
        // The end thread is free during the stall.
        flushEndThread()
        assertEquals(RecordingState.Stopping, state)
        assertTrue(ended.errors.isEmpty())

        engine.endStall()
        ended.await()
        flushEndThread()
        assertEquals(listOf(RecordingError.ENCODER), ended.errors)
        assertEquals(RecordingState.Idle(RecordingError.ENCODER), state)
    }

    @Test
    fun aStopDuringAFailureTeardownReturnsAtOnceAndOnEndedStillRunsOnce() {
        val (session, engine) = recording()
        engine.stalled = true
        engine.events.onFailed(RecordingError.NO_SPACE)
        assertTrue(engine.handedOver.await(5, TimeUnit.SECONDS))
        assertEquals(RecordingState.Stopping, state)

        session.stop(null)
        assertEquals(RecordingState.Stopping, state)
        engine.endStall()
        ended.await()
        flushEndThread()

        assertEquals(listOf(RecordingError.NO_SPACE), ended.errors)
        assertEquals(RecordingState.Idle(RecordingError.NO_SPACE), state)
        assertEquals(1, engine.finishCalls.get())
    }

    @Test
    fun aFailureDuringAStopIsIgnored() {
        val (session, engine) = recording()
        engine.stalled = true
        session.stop(null)
        engine.events.onFailed(RecordingError.WRITE)
        engine.endStall()
        flushEndThread()

        assertTrue(ended.errors.isEmpty())
        assertEquals(RecordingState.Idle(null), state)
        assertEquals(1, engine.finishCalls.get())
    }

    @Test
    fun aFailureAfterStopIsIgnored() {
        val (session, engine) = recording()
        session.stop(null)
        engine.events.onFailed(RecordingError.ENCODER)
        flushEndThread()
        assertTrue(ended.errors.isEmpty())
        assertEquals(RecordingState.Idle(null), state)
    }

    @Test
    fun stopCalledFromOnEndedReturnsImmediately() {
        val (session, engine) = recording()
        ended.action = { session.stop(null) }
        engine.events.onFailed(RecordingError.FOLDER_UNAVAILABLE)
        ended.await()
        flushEndThread()
        assertEquals(RecordingState.Idle(RecordingError.FOLDER_UNAVAILABLE), state)
        assertEquals(1, engine.finishCalls.get())
    }

    // session calls

    @Test
    fun segmentAndAudioEventsUpdateTheRecordingState() {
        val (session, engine) = recording()
        engine.events.onSegmentStarted(1)
        engine.events.onAudioChanged(RecordingAudio.MUTED)
        assertEquals(RecordingState.Recording(1_234L, 1, RecordingAudio.MUTED), state)
        session.setMicMuted(true)
        session.closeVideo()
        assertEquals(listOf("setMicMuted(true)", "closeVideo"), engine.calls)
    }

    @Test
    fun anOpenVideoFailureEndsTheSessionThroughOnEnded() {
        val (session, engine) = recording()
        engine.openVideoError = RecordingError.ENCODER
        val thrown = assertFailsWith<RecordingException> { session.openVideo(1080, 2160, 30, false) }
        assertEquals(RecordingError.ENCODER, thrown.error)
        ended.await()
        flushEndThread()
        assertEquals(listOf(RecordingError.ENCODER), ended.errors)
        assertEquals(RecordingState.Idle(RecordingError.ENCODER), state)
    }

    @Test
    fun anEndedSessionRejectsOpenVideoAndIgnoresOtherCalls() {
        val (session, engine) = recording()
        session.stop(null)
        val thrown = assertFailsWith<RecordingException> { session.openVideo(1080, 2160, 30, false) }
        assertNull(thrown.error)
        session.closeVideo()
        session.setMicMuted(true)
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun anEndedSessionCannotTouchALaterSession() {
        val (old, oldEngine) = recording()
        old.stop(null)

        val (_, newEngine) = recording()
        val recording = state
        old.stop(RecordingError.CAPTURE_LOST)
        oldEngine.events.onSegmentStarted(7)
        oldEngine.events.onAudioChanged(RecordingAudio.UNAVAILABLE)
        oldEngine.events.onFailed(RecordingError.WRITE)
        flushEndThread()

        assertSame(recording, state)
        assertTrue(ended.errors.isEmpty())
        assertEquals(1, oldEngine.finishCalls.get())
        assertEquals(0, newEngine.finishCalls.get())
    }

    // finished files

    @Test
    fun aFinishedFileIsPublishedAlsoWhenTheStopClosesIt() = runBlocking {
        assertTrue(controller.markStarting())
        val session = assertNotNull(controller.beginSession(micAllowed = true, micMuted = false, onEnded = ended.callback))
        val received = async(start = CoroutineStart.UNDISPATCHED) { controller.finishedFiles.take(2).toList() }
        val events = backend.engines.single().events
        events.onFileFinished(RecordingFile("RdestStream_20261206_215803.mp4", "content://tree/doc/1", 1_000L))
        session.stop(null)
        events.onFileFinished(RecordingFile("RdestStream_20261206_220803.mp4", "content://tree/doc/2", 2_000L))
        assertEquals(listOf(1_000L, 2_000L), withTimeout(5_000) { received.await() }.map { it.sizeBytes })
    }

    @Test
    fun clearLastErrorOnlyClearsAnIdleError() {
        backend.blocker = RecordingError.NO_FOLDER
        controller.markStarting()
        controller.clearLastError()
        assertEquals(RecordingState.Idle(null), state)

        backend.blocker = null
        recording()
        val recording = state
        controller.clearLastError()
        assertSame(recording, state)
    }
}
