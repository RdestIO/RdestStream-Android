package info.dvkr.screenstream.whep.internal

internal object CodecNames {

    /** The RTP encoding name the way people write it ("H264" -> "H.264"); unknown names unchanged. */
    fun display(rtpName: String): String = when (rtpName.trim().uppercase()) {
        "H264" -> "H.264"
        "H265", "HEVC" -> "H.265"
        "AV1", "AV1X" -> "AV1"
        "VP8" -> "VP8"
        "VP9" -> "VP9"
        else -> rtpName
    }
}
