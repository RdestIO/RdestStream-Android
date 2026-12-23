package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.internal.DecoderKind.HARDWARE
import info.dvkr.screenstream.whep.internal.DecoderKind.SOFTWARE
import info.dvkr.screenstream.whep.internal.DecoderKind.UNKNOWN
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodecPolicyTest {

    private fun fixture(name: String) = javaClass.getResource("/sdp/$name")!!.readText()

    @Test
    fun onlyASlowCodecOnASoftwareDecoderIsRefused() {
        val policy = CodecPolicy(setOf("AV1"))
        assertFalse(policy.accepts("AV1", SOFTWARE))
        assertTrue(policy.accepts("AV1", HARDWARE))
        assertTrue(policy.accepts("AV1", UNKNOWN))
        assertTrue(policy.accepts("H.264", SOFTWARE))
    }

    @Test
    fun theSlowSetMatchesRtpAndDisplayNames() {
        val policy = CodecPolicy(CodecPolicy.SOFTWARE_TOO_SLOW)
        assertFalse(policy.accepts("H.265", SOFTWARE))
        assertFalse(policy.accepts("hevc", SOFTWARE))
        assertTrue(policy.accepts("AV1", SOFTWARE))
    }

    @Test
    fun theDecoderKindComesFromPowerEfficiencyThenFromTheName() {
        assertEquals(HARDWARE, DecoderKind.of("MediaCodec", null))
        assertEquals(SOFTWARE, DecoderKind.of("libvpx", null))
        assertEquals(SOFTWARE, DecoderKind.of("anything", false))
        assertEquals(UNKNOWN, DecoderKind.of(null, null))
        assertEquals(HARDWARE, DecoderKind.of("OMX.qcom.video.decoder.avc", null))
        assertEquals(SOFTWARE, DecoderKind.of("dav1d", null))
        assertEquals(SOFTWARE, DecoderKind.of("c2.android.avc.decoder", null))
        assertEquals(SOFTWARE, DecoderKind.of("OMX.google.vp8.decoder", null))
        assertEquals(HARDWARE, DecoderKind.of("c2.qti.avc.decoder", null))
        assertEquals(SOFTWARE, DecoderKind.of("OMX.qcom.video.decoder.avc", false))
        assertEquals(UNKNOWN, DecoderKind.of("anything", null))
    }

    @Test
    fun theReceiverOffersEveryLibraryCodecButH265() {
        val offered = Regex("a=rtpmap:\\d+ ([^/\\r\\n]+)/90000").findAll(fixture("library-offer-all-codecs.sdp")).map { it.groupValues[1] }.toList()
        assertTrue("H265" in offered, "the fixture is the library's unfiltered offer: $offered")
        val kept = offered.filter { CodecPolicy.offerable(it) }
        assertEquals(offered.filterNot { it == "H265" }, kept)
        assertFalse(CodecPolicy.offerable("hevc"))
    }

    @Test
    fun noH265PayloadOrItsRetransmissionSurvivesTheOfferCheck() {
        assertEquals(mapOf(106 to "H265", 107 to "rtx"), CodecPolicy.refusedVideoPayloads(fixture("library-offer-all-codecs.sdp")))
        assertEquals(emptyMap(), CodecPolicy.refusedVideoPayloads(fixture("library-offer-h264-only.sdp")))
    }

    @Test
    fun anAnswerInH265IsRefusedBeforeItIsApplied() {
        assertEquals(mapOf(106 to "H265"), CodecPolicy.refusedVideoPayloads(fixture("mediamtx-h265.sdp")))
        assertEquals(emptyMap(), CodecPolicy.refusedVideoPayloads(fixture("mediamtx-h264-opus.sdp")))
        assertEquals(emptyMap(), CodecPolicy.refusedVideoPayloads(fixture("mediamtx-h264-noaudio.sdp")))
        assertEquals(
            mapOf(100 to "hevc"),
            CodecPolicy.refusedVideoPayloads("v=0\nm=video 9 UDP/TLS/RTP/SAVPF 96 100\na=rtpmap:96 VP8/90000\na=rtpmap:100 hevc/90000\n")
        )
    }
}
