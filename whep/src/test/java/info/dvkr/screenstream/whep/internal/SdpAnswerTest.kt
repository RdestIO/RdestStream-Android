package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepMedia
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SdpAnswerTest {

    private fun fixture(name: String) = javaClass.getResource("/sdp/$name")!!.readText()

    @Test
    fun anH264StreamWithOpusHasSound() =
        assertEquals(WhepMedia("H.264", true), SdpAnswer.media(fixture("mediamtx-h264-opus.sdp")))

    @Test
    fun aStreamWithoutAudioHasNoSound() =
        assertEquals(WhepMedia("H.264", false), SdpAnswer.media(fixture("mediamtx-h264-noaudio.sdp")))

    @Test
    fun theAudioFlagOnlySaysWhetherTheAnswerOffersOpus() {
        assertEquals(true, SdpAnswer.media(fixture("mediamtx-h264-opus.sdp")).answerOffersOpus)
        val pcma = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendonly\r\na=rtpmap:96 H264/90000\r\n" +
                "m=audio 9 UDP/TLS/RTP/SAVPF 8\r\na=sendonly\r\na=rtpmap:8 PCMA/8000\r\n"
        assertEquals(WhepMedia(videoCodec = "H.264", answerOffersOpus = false), SdpAnswer.media(pcma))
    }

    @Test
    fun theVideoCodecIsNamedForPeople() =
        assertEquals("H.265", SdpAnswer.media(fixture("mediamtx-h265.sdp")).videoCodec)

    @Test
    fun aRejectedOrInactiveAudioSectionIsNoSound() {
        val video = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendonly\r\na=rtpmap:96 VP8/90000\r\n"
        assertEquals(WhepMedia("VP8", false), SdpAnswer.media(video + "m=audio 0 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"))
        assertEquals(WhepMedia("VP8", false), SdpAnswer.media(video + "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=inactive\r\na=rtpmap:111 opus/48000/2\r\n"))
    }

    @Test
    fun aRejectedVideoSectionHasNoCodec() =
        assertNull(SdpAnswer.media("v=0\r\nm=video 0 UDP/TLS/RTP/SAVPF 96\r\na=rtpmap:96 H264/90000\r\n").videoCodec)

    @Test
    fun theCodecIsTheFirstPayloadOfTheFirstSectionTheServerSends() {
        val answer = "v=0\nm=video 9 UDP/TLS/RTP/SAVPF 96\na=recvonly\na=rtpmap:96 VP8/90000\n" +
                "m=video 9 UDP/TLS/RTP/SAVPF 45 98\na=rtpmap:98 VP9/90000\na=rtpmap:45 AV1/90000\n" +
                "m=audio 9 UDP/TLS/RTP/SAVPF 111\na=sendrecv\na=rtpmap:111 OPUS/48000/2\n"
        assertEquals(WhepMedia("AV1", true), SdpAnswer.media(answer))
    }
}
