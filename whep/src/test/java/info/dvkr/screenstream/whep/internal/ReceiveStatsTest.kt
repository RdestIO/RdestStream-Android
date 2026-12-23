package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepEvent
import org.webrtc.RTCStats
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReceiveStatsTest {

    private fun sample(
        atMs: Long, rx: Long, dec: Long, codec: String? = "H264", decoder: String? = null, powerEfficient: Boolean? = null,
        width: Int = 1920, height: Int = 1080, audioPackets: Long = 0
    ) = ReceiveSample(atMs, codec, decoder, powerEfficient, width, height, rx, dec, 0, 0, audioPackets)

    @Test
    fun theLibraryReportIsReadTheWayItArrives() {
        val stats = mapOf(
            "IT01V" to RTCStats(
                0, "inbound-rtp", "IT01V", mapOf(
                    "kind" to "video", "codecId" to "CIT01_104", "decoderImplementation" to "OMX.qcom.video.decoder.avc",
                    "powerEfficientDecoder" to true, "frameWidth" to 1920L, "frameHeight" to 1080L, "framesReceived" to 900L,
                    "framesDecoded" to 898L, "framesDropped" to 2L, "bytesReceived" to BigInteger.valueOf(15_000_000)
                )
            ),
            "IT01A" to RTCStats(0, "inbound-rtp", "IT01A", mapOf("kind" to "audio", "packetsReceived" to BigInteger.valueOf(1_500))),
            "CIT01_104" to RTCStats(0, "codec", "CIT01_104", mapOf("mimeType" to "video/H264", "clockRate" to 90_000L))
        )
        val s = ReceiveSample.of(42, stats)
        assertEquals(listOf<Any?>(42L, "H264", "OMX.qcom.video.decoder.avc", true, 1920, 1080), listOf(s.atMs, s.codec, s.decoder, s.powerEfficient, s.width, s.height))
        assertEquals(listOf(900L, 898L, 2L, 15_000_000L, 1_500L), listOf(s.framesReceived, s.framesDecoded, s.framesDropped, s.bytesReceived, s.audioPackets))
    }

    @Test
    fun aReportBeforeAnyMediaIsEmpty() {
        val s = ReceiveSample.of(0, emptyMap())
        assertEquals(listOf<Any?>(null, null, null, 0, 0, 0L, 0L, 0L), listOf(s.codec, s.decoder, s.powerEfficient, s.width, s.height, s.framesReceived, s.framesDecoded, s.audioPackets))
    }

    @Test
    fun theFirstDecodedFrameAndEverySizeChangeArePlaying() {
        val m = ReceiveMonitor(7)
        assertEquals(emptyList(), m.next(sample(0, 0, 0, width = 0, height = 0)))
        assertEquals(listOf(WhepEvent.Playing(7, 1920, 1080)), m.next(sample(2_000, 60, 58)))
        assertEquals(emptyList(), m.next(sample(4_000, 120, 118)))
        assertEquals(listOf(WhepEvent.Playing(7, 1280, 720)), m.next(sample(6_000, 180, 178, width = 1280, height = 720)))
    }

    @Test
    fun soundIsReportedOnceWhenItsPacketsArrive() {
        val m = ReceiveMonitor(7)
        assertTrue(m.next(sample(0, 0, 0, audioPackets = 0)).none { it is WhepEvent.AudioReceived })
        assertTrue(WhepEvent.AudioReceived(7) in m.next(sample(2_000, 60, 60, audioPackets = 100)))
        assertTrue(m.next(sample(4_000, 120, 120, audioPackets = 200)).none { it is WhepEvent.AudioReceived })
    }

    @Test
    fun aSlowCodecOnASoftwareDecoderCannotBePlayedOnceTheDecoderIsKnown() {
        val m = ReceiveMonitor(7, policy = CodecPolicy(setOf("AV1")))
        assertEquals(emptyList(), m.next(sample(0, 0, 0, codec = "AV1", width = 0, height = 0)))
        assertEquals(WhepEvent.CannotDecode(7, "AV1", false), m.next(sample(2_000, 60, 60, codec = "AV1", decoder = "dav1d", powerEfficient = false)).last())
    }

    @Test
    fun aHardwareDecoderIsJudgedOnce() {
        val m = ReceiveMonitor(7, policy = CodecPolicy(setOf("AV1")))
        assertEquals(listOf(WhepEvent.Playing(7, 1920, 1080)), m.next(sample(0, 60, 60, codec = "AV1", decoder = "c2.qti.av1.decoder", powerEfficient = true)))
        assertTrue(m.next(sample(2_000, 120, 120, codec = "AV1", decoder = "dav1d", powerEfficient = false)).none { it is WhepEvent.CannotDecode })
    }

    @Test
    fun framesThatArriveButAreNeverDecodedCannotBePlayed() {
        val m = ReceiveMonitor(7)
        val events = (0..3).map { i -> m.next(sample(i * 2_000L, i * 60L, 0, width = 0, height = 0)) }
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(WhepEvent.CannotDecode(7, "H.264", false))), events)
    }

    @Test
    fun playingWaitsForASurfaceThatShowsThePicture() {
        val gate = PictureGate()
        assertEquals(null, gate.playing(WhepEvent.Playing(7, 1920, 1080)))
        assertEquals(null, gate.playing(WhepEvent.Playing(7, 1280, 720)))
        assertEquals(WhepEvent.Playing(7, 1280, 720), gate.surfaces(1))
        assertEquals(null, gate.surfaces(2))
        assertEquals(WhepEvent.Playing(7, 640, 360), gate.playing(WhepEvent.Playing(7, 640, 360)))
    }

    @Test
    fun aSurfaceThatFailedDoesNotMakeItPlaying() {
        val gate = PictureGate()
        assertEquals(null, gate.surfaces(1))
        assertEquals(null, gate.surfaces(0))
        assertEquals(null, gate.playing(WhepEvent.Playing(7, 1920, 1080)))
        assertEquals(WhepEvent.Playing(7, 1920, 1080), gate.surfaces(1))
    }

    @Test
    fun aDecoderThatCannotKeepUpIsOverloaded() {
        val m = ReceiveMonitor(7)
        val last = (0..5).map { i -> m.next(sample(i * 2_000L, i * 60L, i * 20L)) }.last()
        assertEquals(WhepEvent.CannotDecode(7, "H.264", true), last.last())
    }
}
