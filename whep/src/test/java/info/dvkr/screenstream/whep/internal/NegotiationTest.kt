package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NegotiationTest {

    private fun fixture(name: String) = javaClass.getResource("/sdp/$name")!!.readText()

    private fun videoLine(sdp: String) = sdp.lines().first { it.startsWith("m=video") }.trimEnd()

    @Test
    fun theOfferSentLeavesOutH265AndItsRetransmissionEvenWhenThePreferencesWereIgnored() {
        val local = fixture("library-offer-all-codecs.sdp")
        val sent = assertNotNull(Negotiation.offerToSend(local))
        assertEquals(emptyMap(), CodecPolicy.refusedVideoPayloads(sent))
        assertEquals(videoLine(local).replace(" 106 107 ", " "), videoLine(sent))
        val removed = (local.split("\r\n") - sent.split("\r\n").toSet()).filterNot { it.startsWith("m=") }
        assertEquals(9, removed.size, "rtpmap, fmtp and five rtcp-fb lines of 106, rtpmap and fmtp of 107: $removed")
        assertTrue(removed.all { Regex("^a=(rtpmap|fmtp|rtcp-fb):10[67] ").containsMatchIn(it) }, "$removed")
        assertEquals(local.count { it == '\n' } - 9, sent.count { it == '\n' })
        assertTrue(sent.split("\n").dropLast(1).all { it.endsWith("\r") }, "line endings are kept")
    }

    @Test
    fun anOfferWithoutH265IsSentAsItIs() {
        val local = fixture("library-offer-h264-only.sdp")
        assertEquals(local, Negotiation.offerToSend(local))
    }

    @Test
    fun anOfferWithNothingButH265IsNotSent() {
        val local = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 106 107\r\na=recvonly\r\na=rtpmap:106 H265/90000\r\n" +
                "a=rtpmap:107 rtx/90000\r\na=fmtp:107 apt=106\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"
        assertNull(Negotiation.offerToSend(local))
    }

    @Test
    fun anAnswerInH265IsRefusedWithItsCodecBeforeItIsApplied() {
        assertEquals(WhepEvent.CannotDecode(5, "H.265", false), Negotiation.refusal(5, fixture("mediamtx-h265.sdp")))
        val h265SecondPayload = fixture("mediamtx-h264-opus.sdp")
            .replace("m=video 9 UDP/TLS/RTP/SAVPF 104", "m=video 9 UDP/TLS/RTP/SAVPF 104 106")
            .replace("a=rtpmap:104 H264/90000", "a=rtpmap:104 H264/90000\r\na=rtpmap:106 HEVC/90000")
        assertEquals(WhepEvent.CannotDecode(5, "H.265", false), Negotiation.refusal(5, h265SecondPayload))
    }

    @Test
    fun theRealAnswersAreApplied() {
        assertNull(Negotiation.refusal(5, fixture("mediamtx-h264-opus.sdp")))
        assertNull(Negotiation.refusal(5, fixture("mediamtx-h264-noaudio.sdp")))
    }

    @Test
    fun aMalformedAnswerIsRejectedBeforeItIsApplied() {
        val real = fixture("mediamtx-h264-opus.sdp")
        val rejected = WhepEvent.Rejected(5, null, false)
        assertEquals(rejected, Negotiation.refusal(5, real.substringBefore("a=rtpmap:104")), "truncated inside the video section")
        assertEquals(rejected, Negotiation.refusal(5, real.substringBefore("m=video")), "no media section")
        assertEquals(rejected, Negotiation.refusal(5, ""), "empty")
        assertEquals(rejected, Negotiation.refusal(5, "<html>502 Bad Gateway</html>"), "not SDP")
        assertEquals(rejected, Negotiation.refusal(5, real.replace(Regex("a=ice-pwd:[^\\r\\n]*\\r\\n"), "")), "no ICE password")
        val sessionInactive = real.substringBefore("m=video") + "a=inactive\r\n" + "m=video" +
                real.substringAfter("m=video").replace("a=sendonly\r\n", "")
        assertEquals(rejected, Negotiation.refusal(5, sessionInactive), "session-level a=inactive")
        assertNull(SdpAnswer.media(sessionInactive).videoCodec)
    }
}
