package info.dvkr.screenstream.whep.internal

import kotlin.test.Test
import kotlin.test.assertEquals

class CodecNamesTest {

    @Test
    fun rtpNamesAreShownTheWayPeopleWriteThem() {
        assertEquals("H.264", CodecNames.display("h264"))
        assertEquals("H.265", CodecNames.display("H265"))
        assertEquals("H.265", CodecNames.display("HEVC"))
        assertEquals("AV1", CodecNames.display("AV1"))
        assertEquals("AV1", CodecNames.display("AV1X"))
        assertEquals("VP8", CodecNames.display("vp8"))
        assertEquals("VP9", CodecNames.display("VP9"))
        assertEquals("FOO", CodecNames.display("FOO"))
    }

    @Test
    fun aDisplayNameStaysAsItIs() = assertEquals("H.265", CodecNames.display("H.265"))
}
