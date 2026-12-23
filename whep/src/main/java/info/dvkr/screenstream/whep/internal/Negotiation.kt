package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepEvent

/** What may go to the server and what may be applied: the checks a connection makes around the SDP exchange. */
internal object Negotiation {

    private val SERVER_SENDS = setOf("sendonly", "sendrecv")

    /**
     * The offer to send: [localOffer] without H.265 and its retransmission, so that the answer cannot name them even when
     * the codec preferences were ignored. Null when no video codec would be left.
     */
    fun offerToSend(localOffer: String): String? {
        val offer = CodecPolicy.withoutRefusedVideo(localOffer)
        if (CodecPolicy.refusedVideoPayloads(offer).isNotEmpty()) return null
        val video = SdpSection.parse(offer).filter { it.media == "video" }
        return offer.takeIf { video.isNotEmpty() && video.all { it.payloads.isNotEmpty() } }
    }

    /**
     * The event that ends [attempt] instead of applying [answer], or null when it can be applied:
     * [WhepEvent.CannotDecode] naming a codec the player must not receive, [WhepEvent.Rejected] for an answer without
     * a video section the server sends with a known codec, or without ICE credentials and a DTLS fingerprint.
     */
    fun refusal(attempt: Long, answer: String): WhepEvent? {
        val refused = CodecPolicy.refusedVideoPayloads(answer)
        if (refused.isNotEmpty()) {
            val codec = refused.values.firstOrNull { !CodecPolicy.offerable(it) } ?: refused.values.first()
            return WhepEvent.CannotDecode(attempt, CodecNames.display(codec), overloaded = false)
        }
        val lines = answer.split("\r\n", "\n").map { it.trim() }
        val video = SdpSection.parse(answer).firstOrNull { it.media == "video" && it.port != 0 && it.direction in SERVER_SENDS }
        val usable = lines.firstOrNull()?.startsWith("v=") == true &&
                video?.firstCodec() != null &&
                lines.any { it.startsWith("a=ice-ufrag:") } && lines.any { it.startsWith("a=ice-pwd:") } &&
                lines.any { it.startsWith("a=fingerprint:") }
        return if (usable) null else WhepEvent.Rejected(attempt, null, codecMismatch = false)
    }
}
