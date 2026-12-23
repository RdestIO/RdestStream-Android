package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepEvent
import org.webrtc.RTCStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReceiveMonitorGridTest {

    private fun sample(atMs: Long, rx: Long, dec: Long, codec: String? = "H264", decoder: String? = null, powerEfficient: Boolean? = null) =
        ReceiveSample(atMs, codec, decoder, powerEfficient, 1920, 1080, rx, dec, 0, 0, 0)

    @Test
    fun withoutDecodeJudgementNothingDecodedEndsNothing() {
        val m = ReceiveMonitor(7, judgesDecoding = false)
        val events = (0..10).flatMap { i -> m.next(sample(i * 2_000L, i * 60L, 0)) }
        assertEquals(emptyList(), events)
        val overloaded = ReceiveMonitor(8, judgesDecoding = false)
        assertTrue((0..10).flatMap { i -> overloaded.next(sample(i * 2_000L, i * 60L, i * 20L)) }.none { it is WhepEvent.CannotDecode })
    }

    @Test
    fun withoutDecodeJudgementTheCodecRuleStillEnds() {
        val m = ReceiveMonitor(7, judgesDecoding = false)
        assertEquals(WhepEvent.CannotDecode(7, "H.265", false), m.next(sample(0, 60, 60, codec = "H265", decoder = "c2.android.hevc.decoder", powerEfficient = false)).last())
    }

    @Test
    fun withoutDecodeJudgementPlayingAndSoundStillGoOut() {
        val m = ReceiveMonitor(7, judgesDecoding = false)
        val s = ReceiveSample(2_000, "H264", null, null, 1280, 720, 60, 60, 0, 0, 10)
        assertEquals(listOf(WhepEvent.AudioReceived(7), WhepEvent.Playing(7, 1280, 720)), m.next(s))
    }

    @Test
    fun theDefaultStillJudges() {
        val m = ReceiveMonitor(7)
        val events = (0..3).map { i -> m.next(sample(i * 2_000L, i * 60L, 0)) }
        assertEquals(listOf(WhepEvent.CannotDecode(7, "H.264", false)), events.last())
    }

    @Test
    fun theLostPacketsAreRead() {
        fun video(vararg extra: Pair<String, Any>) = mapOf(
            "IT01V" to RTCStats(0, "inbound-rtp", "IT01V", mapOf<String, Any>("kind" to "video", "framesReceived" to 900L) + extra),
            "IT01A" to RTCStats(0, "inbound-rtp", "IT01A", mapOf<String, Any>("kind" to "audio", "packetsLost" to 99))
        )
        assertEquals(12L, ReceiveSample.of(0, video("packetsLost" to 12)).packetsLost)
        assertEquals(0L, ReceiveSample.of(0, video()).packetsLost, "only the video stream's loss counts")
    }
}
