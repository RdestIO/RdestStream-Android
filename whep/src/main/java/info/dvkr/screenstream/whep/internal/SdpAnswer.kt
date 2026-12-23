package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepMedia

internal object SdpAnswer {

    private val SERVER_SENDS = setOf("sendonly", "sendrecv")

    /**
     * Video: the first payload of the first open `m=video` section the server sends. Audio: an open `m=audio` section
     * the server sends whose first payload is Opus (task 0, D8: MediaMTX answers PCMU with no packets for a stream
     * without audio or with AAC).
     */
    fun media(answer: String): WhepMedia {
        val sections = SdpSection.parse(answer)
        val video = sections.firstOrNull { it.media == "video" && it.port != 0 && it.direction in SERVER_SENDS }
        val audio = sections.firstOrNull { it.media == "audio" && it.port != 0 && it.direction in SERVER_SENDS }
        return WhepMedia(
            videoCodec = video?.firstCodec()?.let(CodecNames::display),
            answerOffersOpus = audio?.firstCodec().equals("opus", ignoreCase = true)
        )
    }
}

/**
 * An `m=` section: [direction] is the session-level one (else `sendrecv`) when the section has none, [codecs] the
 * `rtpmap` names, [formats] the `fmtp` values.
 */
internal class SdpSection(
    val media: String,
    val port: Int,
    val payloads: List<Int>,
    val direction: String,
    val codecs: Map<Int, String>,
    val formats: Map<Int, String>
) {
    fun firstCodec(): String? = payloads.firstOrNull()?.let(codecs::get)

    /** The payload that [payload] repairs (`apt=` of an rtx payload), or null. */
    fun associatedPayload(payload: Int): Int? =
        formats[payload]?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("apt=") }?.substringAfter('=')?.toIntOrNull()

    companion object {
        private val DIRECTIONS = setOf("sendrecv", "sendonly", "recvonly", "inactive")

        fun parse(sdp: String): List<SdpSection> {
            val sections = mutableListOf<SdpSection>()
            var current: Builder? = null
            var sessionDirection = "sendrecv"
            for (line in sdp.split("\r\n", "\n").map { it.trim() }) {
                if (line.startsWith("m=")) {
                    current?.let { sections += it.build() }
                    current = Builder(line.removePrefix("m=").split(' ').filter { it.isNotEmpty() }, sessionDirection)
                    continue
                }
                val attribute = line.removePrefix("a=")
                val section = current
                if (section == null) {
                    if (line.startsWith("a=") && attribute in DIRECTIONS) sessionDirection = attribute
                    continue
                }
                when {
                    !line.startsWith("a=") -> Unit
                    attribute in DIRECTIONS -> section.direction = attribute
                    attribute.startsWith("rtpmap:") -> section.payloadValue(attribute.removePrefix("rtpmap:"))
                        ?.let { (payload, value) -> section.codecs[payload] = value.substringBefore('/').trim() }

                    attribute.startsWith("fmtp:") -> section.payloadValue(attribute.removePrefix("fmtp:"))
                        ?.let { (payload, value) -> section.formats[payload] = value.trim() }
                }
            }
            current?.let { sections += it.build() }
            return sections
        }
    }

    private class Builder(mLine: List<String>, var direction: String) {
        private val media = mLine.getOrNull(0).orEmpty()
        private val port = mLine.getOrNull(1)?.substringBefore('/')?.toIntOrNull() ?: 0
        private val payloads = mLine.drop(3).mapNotNull { it.toIntOrNull() }
        val codecs = mutableMapOf<Int, String>()
        val formats = mutableMapOf<Int, String>()

        fun payloadValue(value: String): Pair<Int, String>? =
            value.substringBefore(' ').toIntOrNull()?.let { it to value.substringAfter(' ', "") }

        fun build() = SdpSection(media, port, payloads, direction, codecs, formats)
    }
}
