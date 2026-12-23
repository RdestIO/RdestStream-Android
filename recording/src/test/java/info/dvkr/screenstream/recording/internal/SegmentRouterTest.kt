package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.RecordingError
import java.nio.ByteBuffer
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SegmentRouterTest {

    private class FakeTarget(override val name: String) : SegmentTarget<String> {
        var free: Long? = Long.MAX_VALUE
        var startedWith: Pair<String, String?>? = null
        val video = mutableListOf<Long>()
        val keys = mutableListOf<Long>()
        val audio = mutableListOf<Long>()
        var finished = false
        var discarded = false
        var finishResult = true
        var failWrites = false

        override fun availableBytes(): Long? = free
        override fun start(videoFormat: String, audioFormat: String?) {
            check(startedWith == null)
            startedWith = videoFormat to audioFormat
        }

        override fun writeVideo(sample: EncodedSample) {
            check(startedWith != null && finished.not())
            if (failWrites) throw IllegalStateException("write failed")
            video += sample.ptsUs
            if (sample.isKeyFrame) keys += sample.ptsUs
        }

        override fun writeAudio(sample: EncodedSample) {
            check(startedWith != null && finished.not())
            if (failWrites) throw IllegalStateException("write failed")
            audio += sample.ptsUs
        }

        override fun finish(): Boolean {
            check(finished.not())
            finished = true
            return finishResult
        }

        override fun discard() {
            check(startedWith == null)
            discarded = true
        }
    }

    private class FakeFactory : SegmentFactory<String> {
        val created = mutableListOf<FakeTarget>()
        var failWith: RecordingError? = null
        var failure: RecordingFailure? = null
        override fun create(): SegmentTarget<String> {
            failWith?.let { throw RecordingFailure(it, "test") }
            failure?.let { throw it }
            return FakeTarget("file${created.size + 1}").also { created += it }
        }
    }

    private class Events : SegmentRouter.Listener {
        var syncRequests = 0
        val segments = mutableListOf<Int>()
        var audioGivenUp = 0
        val failures = mutableListOf<RecordingError>()
        override fun requestSyncFrame() {
            syncRequests++
        }

        override fun onSegmentStarted(index: Int) {
            segments += index
        }

        override fun onAudioGivenUp() {
            audioGivenUp++
        }

        override fun onFailed(error: RecordingError) {
            failures += error
        }
    }

    private val frameUs = 33_333L
    private val tenMinutesUs = SegmentPolicy.ROTATE_AFTER_US

    private val factory = FakeFactory()
    private val events = Events()
    private val first = FakeTarget("first")

    private fun v(ptsUs: Long, key: Boolean = false) = EncodedSample(ByteBuffer.allocate(8), ptsUs, key)
    private fun a(ptsUs: Long) = EncodedSample(ByteBuffer.allocate(4), ptsUs, false)

    private fun router(audio: Boolean) = SegmentRouter(factory, audio, events)

    /** Opens [first] with formats known and writes its first key frame at [startUs]. */
    private fun started(audio: Boolean, startUs: Long = 0L): SegmentRouter<String> = router(audio).apply {
        openInput(first)
        onVideoFormat("v")
        if (audio) onAudioFormat("a")
        onVideo(v(startUs, key = true))
    }

    @BeforeTest
    fun initLogger() {
        TestLogger.ensureInitialized()
    }

    // first file

    @Test
    fun firstFileStartsOnTheFirstKeyFrameOnceEveryFormatIsKnown() {
        val router = router(audio = true)
        router.openInput(first)
        router.onVideo(v(0, key = true))                  // no video format yet
        router.onVideoFormat("v")
        router.onVideo(v(frameUs, key = true))            // no audio format yet
        assertEquals(0, events.syncRequests)
        router.onAudioFormat("a")
        router.onVideo(v(2 * frameUs))                    // ready, delta frame: ask for a key frame once
        router.onVideo(v(3 * frameUs))
        assertEquals(1, events.syncRequests)
        assertNull(first.startedWith)

        router.onVideo(v(4 * frameUs, key = true))
        assertEquals("v" to "a", first.startedWith)
        assertEquals(listOf(4 * frameUs), first.video)
        assertEquals(listOf(0), events.segments)
    }

    @Test
    fun audioBeforeTheFilesFirstVideoFrameIsDropped() {
        val router = started(audio = true, startUs = 100_000)
        router.onAudio(a(90_000))
        router.onAudio(a(100_000))
        router.onAudio(a(121_333))
        assertEquals(listOf(100_000L, 121_333L), first.audio)
    }

    @Test
    fun withoutAnAudioFormatTheFileGoesVideoOnlyAfterTwoSeconds() {
        val router = router(audio = true)
        router.openInput(first)
        router.onVideoFormat("v")
        router.onVideo(v(1_000_000, key = true))
        router.onVideo(v(2_999_999, key = true))
        assertNull(first.startedWith)
        assertEquals(0, events.audioGivenUp)

        router.onVideo(v(3_000_000, key = true))
        assertEquals(1, events.audioGivenUp)
        assertEquals("v" to null, first.startedWith)

        router.onAudioFormat("a")
        router.onAudio(a(3_100_000))
        assertTrue(first.audio.isEmpty())
    }

    // rotation

    @Test
    fun rotationSwitchesAtAKeyFrameAfterTenMinutesWithoutLosingFrames() {
        val router = started(audio = true)
        router.onVideo(v(tenMinutesUs - frameUs))
        router.onVideo(v(tenMinutesUs))                   // due: delta frame stays in the first file, key frame asked
        router.onVideo(v(tenMinutesUs + frameUs))
        assertEquals(1, events.syncRequests)
        assertTrue(factory.created.isEmpty())

        val switchUs = tenMinutesUs + 2 * frameUs
        router.onVideo(v(switchUs, key = true))
        val second = factory.created.single()
        assertEquals("v" to "a", second.startedWith)
        assertEquals(listOf(switchUs), second.video)
        assertEquals(listOf(0L, tenMinutesUs - frameUs, tenMinutesUs, tenMinutesUs + frameUs), first.video)
        assertEquals(listOf(0, 1), events.segments)

        // Audio below the switch still belongs to the first file, which stays open until audio passes the switch.
        router.onAudio(a(switchUs - 10_000))
        assertFalse(first.finished)
        router.onAudio(a(switchUs + 11_333))
        assertTrue(first.finished)
        assertEquals(listOf(switchUs - 10_000), first.audio)
        assertEquals(listOf(switchUs + 11_333), second.audio)
    }

    @Test
    fun withoutAudioTheOldFileClosesAtTheSwitch() {
        val router = started(audio = false)
        router.onVideo(v(tenMinutesUs, key = true))
        val second = factory.created.single()
        assertTrue(first.finished)
        assertEquals("v" to null, second.startedWith)
        assertEquals(listOf(0, 1), events.segments)
    }

    @Test
    fun aStalledAudioTrackDoesNotHoldThePreviousFileOpen() {
        val router = started(audio = true)
        router.onAudio(a(10_000))
        router.onVideo(v(tenMinutesUs, key = true))
        router.onVideo(v(tenMinutesUs + 1_999_999))
        assertFalse(first.finished)
        router.onVideo(v(tenMinutesUs + 2_000_000))
        assertTrue(first.finished)
    }

    @Test
    fun aSecondRotationForcesAStillHeldFileClosed() {
        val router = SegmentRouter(factory, true, events, rotateAfterUs = 1_000_000, audioWaitUs = 5_000_000)
        router.openInput(first)
        router.onVideoFormat("v")
        router.onAudioFormat("a")
        router.onVideo(v(0, key = true))
        router.onVideo(v(1_000_000, key = true))
        router.onVideo(v(2_000_000, key = true))
        assertTrue(first.finished)
        assertFalse(factory.created[0].finished)
        assertEquals(listOf(0, 1, 2), events.segments)
    }

    @Test
    fun noSpaceForTheNextFileClosesTheCurrentOneAndFails() {
        val router = started(audio = false)
        factory.failWith = RecordingError.NO_SPACE
        router.onVideo(v(tenMinutesUs, key = true))
        assertTrue(first.finished)
        assertEquals(listOf(RecordingError.NO_SPACE), events.failures)
        router.onVideo(v(tenMinutesUs + frameUs))
        assertEquals(listOf(0L), first.video)
    }

    @Test
    fun aLostFolderAtTheSwitchFailsWithFolderUnavailable() {
        val router = started(audio = true)
        factory.failWith = RecordingError.FOLDER_UNAVAILABLE
        router.onVideo(v(tenMinutesUs, key = true))
        assertTrue(first.finished)
        assertEquals(listOf(RecordingError.FOLDER_UNAVAILABLE), events.failures)
    }

    // The next file, from the same factory as the first: an I/O failure with the folder still there stays a write failure.
    @Test
    fun anIoFailureAtTheSwitchWithTheFolderThereFailsWithWrite() {
        val router = started(audio = true)
        factory.failure = FolderFailure.fileNotCreated("createDocument(next.mp4.part)", IllegalStateException("Failed to touch")) { FolderAccess.REACHABLE }
        router.onVideo(v(tenMinutesUs, key = true))
        assertTrue(first.finished)
        assertEquals(listOf(RecordingError.WRITE), events.failures)
    }

    // reopen

    @Test
    fun reopenStartsANewFileAtTheNewInputsFirstKeyFrame() {
        val router = started(audio = true)
        router.onAudio(a(1_000))
        assertTrue(router.closeInput())
        assertTrue(first.finished)
        router.onVideo(v(frameUs, key = true))            // the old encoder's tail after close
        assertEquals(listOf(0L), first.video)

        val second = FakeTarget("second")
        router.openInput(second)
        router.onVideo(v(5_000_000, key = true))          // the new encoder has not reported its format yet
        assertNull(second.startedWith)
        router.onVideoFormat("v2")
        router.onVideo(v(5_033_333, key = true))
        assertEquals("v2" to "a", second.startedWith)
        assertEquals(listOf(0, 1), events.segments)
    }

    @Test
    fun closingAnInputThatNeverStartedAFileDiscardsIt() {
        val router = router(audio = true)
        router.openInput(first)
        assertTrue(router.closeInput())
        assertTrue(first.discarded)
        assertFalse(first.finished)
    }

    @Test
    fun aFileThatCannotBeFinalizedIsReported() {
        val router = started(audio = false)
        first.finishResult = false
        assertFalse(router.closeInput())
    }

    // audio loss

    @Test
    fun audioEndingClosesTheHeldFileAndLaterFilesAreVideoOnly() {
        val router = started(audio = true)
        router.onAudio(a(10_000))
        router.onVideo(v(tenMinutesUs, key = true))
        assertFalse(first.finished)
        router.onAudioEnded()
        assertTrue(first.finished)
        router.onAudio(a(tenMinutesUs + 50_000))
        assertTrue(factory.created[0].audio.isEmpty())

        router.onVideo(v(2 * tenMinutesUs, key = true))
        assertEquals("v" to null, factory.created[1].startedWith)
    }

    @Test
    fun aFileWhoseAudioTrackGotNoSampleGetsOneBeforeClosing() {
        val router = router(audio = true)
        router.openInput(first)
        router.onVideoFormat("v")
        router.onAudioFormat("a")
        router.onVideo(v(500_000, key = true))
        router.onAudio(a(490_000))                        // below the file's first video frame: not written
        assertTrue(first.audio.isEmpty())
        router.closeInput()
        assertEquals(listOf(500_000L), first.audio)
        assertTrue(first.finished)
    }

    // free space and write errors

    @Test
    fun periodicCheckBelowTheThresholdClosesCleanlyAndFailsOnce() {
        val router = started(audio = false)
        first.free = FreeSpace.MIN_BYTES - 1
        router.checkSpace()
        assertTrue(first.finished)
        assertEquals(listOf(RecordingError.NO_SPACE), events.failures)
        router.checkSpace()
        assertEquals(1, events.failures.size)
    }

    @Test
    fun periodicCheckWithEnoughOrUnknownSpaceChangesNothing() {
        val router = started(audio = false)
        first.free = FreeSpace.MIN_BYTES
        router.checkSpace()
        first.free = null
        router.checkSpace()
        assertFalse(first.finished)
        assertTrue(events.failures.isEmpty())
    }

    @Test
    fun aWriteErrorFailsOnceWithWrite() {
        val router = started(audio = true)
        first.failWrites = true
        router.onVideo(v(frameUs))
        router.onVideo(v(2 * frameUs))
        router.onAudio(a(3 * frameUs))
        assertEquals(listOf(RecordingError.WRITE), events.failures)
        assertTrue(first.finished)
    }

    @Test
    fun nonIncreasingTimestampsAreDropped() {
        val router = started(audio = true, startUs = 100)
        router.onVideo(v(100))
        router.onVideo(v(90))
        router.onVideo(v(200))
        router.onAudio(a(150))
        router.onAudio(a(150))
        router.onAudio(a(140))
        assertEquals(listOf(100L, 200L), first.video)
        assertEquals(listOf(150L), first.audio)
        assertTrue(events.failures.isEmpty())
    }
}
