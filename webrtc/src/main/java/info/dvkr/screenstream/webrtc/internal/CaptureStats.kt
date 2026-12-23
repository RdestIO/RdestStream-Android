package info.dvkr.screenstream.webrtc.internal

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.DiagnosticStats
import info.dvkr.screenstream.common.getLog
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import java.util.concurrent.atomic.AtomicLong

/**
 * Frame counters for the capture and recording path, logged at debug level every 2 s as one `RECSTAT` line: frames at
 * the tap (arrival and frame-time gaps), frames offered to the recorder, skipped by the frame-rate cap, posted while a
 * draw was still in flight, drawn, queue and draw times, texture hold time. Off unless [enabled] ([DiagnosticStats]).
 */
internal object CaptureStats {
    @Volatile
    internal var enabled: Boolean = false

    private const val WINDOW_NS = 2_000_000_000L
    private const val MISSED_FRAME_GAP_NS = 25_000_000L

    private class MeanMax {
        var n = 0L
        var sumNs = 0L
        var maxNs = 0L
        fun add(ns: Long) {
            n++; sumNs += ns; if (ns > maxNs) maxNs = ns
        }

        fun take(): String {
            val s = if (n == 0L) "-/-" else "%.1f/%.1f".format(sumNs / n / 1e6, maxNs / 1e6)
            n = 0; sumNs = 0; maxNs = 0
            return s
        }
    }

    private val lock = Any()
    private var windowStartNs = 0L
    private var tapN = 0
    private var lastArrivalNs = 0L
    private var arrivalGapMaxNs = 0L
    private var lastFrameNs = 0L
    private var frameGapMaxNs = 0L
    private var frameGapsOver25 = 0
    private var tapWidth = 0
    private var tapHeight = 0
    private var offered = 0
    private var capSkipped = 0
    private var postedBusy = 0
    private var drawn = 0
    private val queueTime = MeanMax()
    private val drawTime = MeanMax()
    private val holdTime = MeanMax()

    /** SurfaceTextureHelper thread, every captured frame. */
    fun onTap(frame: VideoFrame) {
        if (!enabled) return
        val now = System.nanoTime()
        val line = synchronized(lock) {
            if (windowStartNs == 0L) windowStartNs = now
            tapN++
            if (lastArrivalNs != 0L) arrivalGapMaxNs = maxOf(arrivalGapMaxNs, now - lastArrivalNs)
            lastArrivalNs = now
            val ts = frame.timestampNs
            if (lastFrameNs != 0L) {
                val gap = ts - lastFrameNs
                frameGapMaxNs = maxOf(frameGapMaxNs, gap)
                if (gap > MISSED_FRAME_GAP_NS) frameGapsOver25++
            }
            lastFrameNs = ts
            tapWidth = frame.buffer.width
            tapHeight = frame.buffer.height
            if (now - windowStartNs < WINDOW_NS) return
            val sec = (now - windowStartNs) / 1e9
            val s = "RECSTAT tap=$tapN (%.1f fps) ${tapWidth}x$tapHeight arrGapMax=%.1f frameGapMax=%.1f frameGaps>25ms=$frameGapsOver25 "
                .format(tapN / sec, arrivalGapMaxNs / 1e6, frameGapMaxNs / 1e6) +
                    "offered=$offered capSkipped=$capSkipped postedBusy=$postedBusy drawn=$drawn (%.1f fps) oldRule=$oldRuleDrawn ".format(drawn / sec) +
                    "queueMs=${queueTime.take()} drawMs=${drawTime.take()} holdMs=${holdTime.take()}"
            windowStartNs = now
            tapN = 0; arrivalGapMaxNs = 0; frameGapMaxNs = 0; frameGapsOver25 = 0
            offered = 0; capSkipped = 0; postedBusy = 0; drawn = 0; oldRuleDrawn = 0
            s
        }
        XLog.d(getLog("CaptureStats", line))
    }

    fun onOffered() {
        if (enabled) synchronized(lock) { offered++ }
    }

    fun onCapSkipped() {
        if (enabled) synchronized(lock) { capSkipped++ }
    }

    // What the cap of 1.9.0 before the credit cap (at least 1/maxFps - 4 ms after the last drawn frame) would have drawn
    // out of the same frames, for comparison.
    private var oldRuleLastNs = Long.MIN_VALUE
    private var oldRuleDrawn = 0

    fun onCapInput(ptsNs: Long, maxFps: Int) {
        if (!enabled) return
        val minIntervalNs = if (maxFps > 0) 1_000_000_000L / maxFps - 4_000_000L else 1L
        synchronized(lock) {
            if (oldRuleLastNs == Long.MIN_VALUE || ptsNs - oldRuleLastNs >= minIntervalNs) {
                oldRuleLastNs = ptsNs
                oldRuleDrawn++
            }
        }
    }

    fun onPostedBusy() {
        if (enabled) synchronized(lock) { postedBusy++ }
    }

    /** Draw thread: [queueNs] from the post to the start of the draw, [drawNs] the draw and swap. */
    fun onDrawn(queueNs: Long, drawNs: Long) {
        if (enabled) synchronized(lock) {
            drawn++; queueTime.add(queueNs); drawTime.add(drawNs)
        }
    }

    /** Texture hold on the SurfaceTextureHelper: new buffer -> destroyed (the helper delivers nothing meanwhile). */
    val holdMonitor: SurfaceTextureHelper.FrameRefMonitor = object : SurfaceTextureHelper.FrameRefMonitor {
        private val newNs = AtomicLong(0L)
        override fun onNewBuffer(textureBuffer: VideoFrame.TextureBuffer) {
            if (enabled) newNs.set(System.nanoTime())
        }

        override fun onRetainBuffer(textureBuffer: VideoFrame.TextureBuffer) = Unit
        override fun onReleaseBuffer(textureBuffer: VideoFrame.TextureBuffer) = Unit
        override fun onDestroyBuffer(textureBuffer: VideoFrame.TextureBuffer) {
            if (!enabled) return
            val t = newNs.get()
            if (t != 0L) synchronized(lock) { holdTime.add(System.nanoTime() - t) }
        }
    }
}
