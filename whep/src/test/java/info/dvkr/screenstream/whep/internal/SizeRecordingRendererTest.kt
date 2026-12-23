package info.dvkr.screenstream.whep.internal

import org.webrtc.VideoFrame
import kotlin.test.Test
import kotlin.test.assertEquals

class SizeRecordingRendererTest {

    private class Buffer(private val w: Int, private val h: Int) : VideoFrame.Buffer {
        override fun getWidth(): Int = w
        override fun getHeight(): Int = h
        override fun toI420(): VideoFrame.I420Buffer? = null
        override fun retain() = Unit
        override fun release() = Unit
        override fun cropAndScale(cropX: Int, cropY: Int, cropWidth: Int, cropHeight: Int, scaleWidth: Int, scaleHeight: Int): VideoFrame.Buffer = this
    }

    // A renderer that was never initialised drops every frame it is handed, after the size is kept.
    @Test
    fun theLatestFrameHandedOverGivesTheSizeBeforeRotation() {
        val renderer = SizeRecordingRenderer("test")
        assertEquals(0 to 0, renderer.lastFrameSize())
        renderer.onFrame(VideoFrame(Buffer(1280, 720), 90, 0))
        assertEquals(1280 to 720, renderer.lastFrameSize(), "rotation 90 does not swap it: the stats report the buffer")
        renderer.onFrame(VideoFrame(Buffer(378, 756), 0, 33_000_000))
        assertEquals(378 to 756, renderer.lastFrameSize())
    }
}
