package info.dvkr.screenstream.recording.internal

import android.graphics.SurfaceTexture
import android.media.MediaFormat
import android.view.Surface
import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingException
import info.dvkr.screenstream.recording.RecordingFile
import java.util.Collections
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** [RecordingEngineImpl] over fake codecs and a fake writer: the order in which it stops the encoders and hands files to the writer. */
class RecordingEngineImplTest {

    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val surface = Surface(SurfaceTexture(0))

    private inner class FakeVideo(private val name: String) : EngineVideo {
        var stopThrows: Throwable? = null
        override val width: Int = 1080
        override val height: Int = 2160
        override val fps: Int = 30
        override val bitrate: Int = 8_000_000
        override val inputSurface: Surface = surface
        override fun start() {
            calls += "$name.start"
        }

        override fun stop(eosTimeoutMs: Long) {
            calls += "$name.stop"
            stopThrows?.let { throw it }
        }

        override fun requestSyncFrame() = Unit
    }

    private inner class FakeAudio : EngineAudio {
        override val micLive: Boolean = true
        override var muted: Boolean = false
        override fun requestStop() = Unit
        override fun stop(timeoutMs: Long) {
            calls += "audio.stop"
        }
    }

    private inner class FakeWriter : EngineWriter<MediaFormat> {
        var onFinalized: ((RecordingError?) -> Unit)? = null
        override fun openInput(target: SegmentTarget<MediaFormat>) {
            calls += "writer.openInput(${target.name})"
        }

        override fun onVideoFormat(format: MediaFormat) = Unit
        override fun onAudioFormat(format: MediaFormat) = Unit
        override fun onVideo(sample: EncodedSample) = Unit
        override fun onAudio(sample: EncodedSample) = Unit
        override fun onAudioEnded() {
            calls += "writer.onAudioEnded"
        }

        override fun closeInput() {
            calls += "writer.closeInput"
        }

        override fun discard(target: SegmentTarget<MediaFormat>) {
            calls += "writer.discard(${target.name})"
        }

        override fun finish(onFinalized: (RecordingError?) -> Unit) {
            calls += "writer.finish"
            this.onFinalized = onFinalized
        }
    }

    private inner class FakeTarget(override val name: String) : SegmentTarget<MediaFormat> {
        override fun availableBytes(): Long? = null
        override fun start(videoFormat: MediaFormat, audioFormat: MediaFormat?) = Unit
        override fun writeVideo(sample: EncodedSample) = Unit
        override fun writeAudio(sample: EncodedSample) = Unit
        override fun finish(): Boolean = true
        override fun discard() {
            calls += "target.discard($name)"
        }
    }

    private inner class FakeParts : EngineParts {
        val videos = mutableListOf<FakeVideo>()
        val writer = FakeWriter()
        var onOverflow: (() -> Unit)? = null
        override fun startAudio(micAllowed: Boolean, micMuted: Boolean, output: RecordingAudioCapture.Output): EngineAudio = FakeAudio()
        override fun createVideo(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean, output: RecordingVideoEncoder.Output): EngineVideo =
            FakeVideo("video${videos.size + 1}").also { videos += it }

        override fun createWriter(
            factory: SegmentFactory<MediaFormat>, listener: SegmentRouter.Listener, onOverflow: () -> Unit
        ): EngineWriter<MediaFormat> {
            this.onOverflow = onOverflow
            return writer
        }
    }

    private class Events : EngineEvents {
        val failures: MutableList<RecordingError> = Collections.synchronizedList(mutableListOf())
        override fun onSegmentStarted(index: Int) = Unit
        override fun onAudioChanged(audio: RecordingAudio) = Unit
        override fun onFileFinished(file: RecordingFile) = Unit
        override fun onFailed(error: RecordingError) {
            failures += error
        }
    }

    private var created = 1
    private val factory = SegmentFactory<MediaFormat> { FakeTarget("file${++created}") }
    private val parts = FakeParts()
    private val events = Events()
    private lateinit var engine: RecordingEngineImpl

    @BeforeTest
    fun setUp() {
        TestLogger.ensureInitialized()
        engine = RecordingEngineImpl(factory, FakeTarget("file1"), micAllowed = true, micMuted = false, events = events, parts = parts)
        calls.clear()
    }

    @Test
    fun closeVideoStopsTheEncoderBeforeItHandsTheInputToTheWriter() {
        engine.openVideo(1080, 2160, 30, repeatPreviousFrame = false)
        engine.closeVideo()
        assertEquals(listOf("writer.openInput(file1)", "video1.start", "video1.stop", "writer.closeInput"), calls)
    }

    @Test
    fun aReopenClosesTheOldInputBeforeTheNextFileIsHandedOver() {
        engine.openVideo(1080, 2160, 30, repeatPreviousFrame = false)
        engine.openVideo(2160, 1080, 30, repeatPreviousFrame = false)
        assertEquals(
            listOf("writer.openInput(file1)", "video1.start", "video1.stop", "writer.closeInput", "writer.openInput(file2)", "video2.start"),
            calls
        )
    }

    @Test
    fun finishStopsTheVideoThenTheAudioThenHandsTheFilesToTheWriter() {
        engine.openVideo(1080, 2160, 30, repeatPreviousFrame = false)
        calls.clear()
        val results = mutableListOf<RecordingError?>()
        engine.finish { results += it }
        assertEquals(listOf("video1.stop", "audio.stop", "writer.finish"), calls)
        assertTrue(results.isEmpty(), "the outcome is the writer's, reported when the files are final")

        assertNotNull(parts.writer.onFinalized).invoke(null)
        assertEquals(listOf<RecordingError?>(null), results)
    }

    @Test
    fun aFirstFileThatNeverOpenedIsDiscardedThroughTheWriter() {
        engine.finish {}
        assertEquals(listOf("audio.stop", "writer.discard(file1)", "writer.finish"), calls)
    }

    @Test
    fun anEncoderStopThatThrowsStillStopsTheAudioAndHandsTheFilesOver() {
        engine.openVideo(1080, 2160, 30, repeatPreviousFrame = false)
        parts.videos.single().stopThrows = InterruptedException("test")
        calls.clear()
        engine.finish {}
        assertEquals(listOf("video1.stop", "audio.stop", "writer.finish"), calls)
    }

    @Test
    fun aWriterOverflowEndsTheSessionWithWriteAtOnce() {
        assertNotNull(parts.onOverflow).invoke()
        assertEquals(listOf(RecordingError.WRITE), events.failures)
    }

    @Test
    fun afterFinishOpenVideoThrowsAndCloseVideoAndASecondFinishDoNothing() {
        engine.finish {}
        calls.clear()
        assertFailsWith<RecordingException> { engine.openVideo(1080, 2160, 30, repeatPreviousFrame = false) }
        engine.closeVideo()
        engine.finish {}
        assertEquals(emptyList<String>(), calls)
    }
}
