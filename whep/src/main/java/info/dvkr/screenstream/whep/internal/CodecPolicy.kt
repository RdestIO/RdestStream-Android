package info.dvkr.screenstream.whep.internal

/** Codec names in [softwareTooSlow] and in [accepts] may be RTP names ("H265") or display names ("H.265"). */
internal class CodecPolicy(softwareTooSlow: Set<String>) {

    private val tooSlow: Set<String> = softwareTooSlow.mapTo(HashSet(), CodecNames::display)

    fun accepts(codec: String, decoder: DecoderKind): Boolean =
        decoder != DecoderKind.SOFTWARE || CodecNames.display(codec) !in tooSlow

    companion object {
        /** Task 0, D2. */
        val SOFTWARE_TOO_SLOW: Set<String> = setOf("H265")

        /**
         * Never offered and never applied: an H.265 answer kills the process with a native SIGSEGV in libwebrtc 1.3.10
         * within 130 ms of being applied, before any stats sample, taking the app's own WebRTC publish with it (task 0, D1).
         */
        val NEVER_RECEIVED: Set<String> = setOf("H265")

        private val neverReceived: Set<String> = NEVER_RECEIVED.mapTo(HashSet(), CodecNames::display)

        /** Whether a receive codec capability named [rtpName] may go into the offer. */
        fun offerable(rtpName: String): Boolean = CodecNames.display(rtpName) !in neverReceived

        /**
         * Payloads of every `m=video` section in [sdp] that carry a codec of [NEVER_RECEIVED] or repair one (`apt=`),
         * with their `rtpmap` names. An offer or an answer with any of them must not be sent or applied.
         */
        fun refusedVideoPayloads(sdp: String): Map<Int, String> {
            val refused = linkedMapOf<Int, String>()
            SdpSection.parse(sdp).filter { it.media == "video" }.forEach { section ->
                val carried = section.codecs.filterValues { !offerable(it) }
                refused += carried
                section.codecs.forEach { (payload, name) ->
                    if (section.associatedPayload(payload)?.let(carried::containsKey) == true) refused[payload] = name
                }
            }
            return refused
        }

        private val PAYLOAD_ATTRIBUTES = listOf("a=rtpmap:", "a=fmtp:", "a=rtcp-fb:")

        /**
         * [sdp] without the [refusedVideoPayloads] of each `m=video` section: off its `m=` line, and without their
         * `rtpmap`, `fmtp` and `rtcp-fb` lines. Everything else, line endings included, is kept as it is.
         */
        fun withoutRefusedVideo(sdp: String): String {
            val eol = if ("\r\n" in sdp) "\r\n" else "\n"
            val blocks = mutableListOf(mutableListOf<String>())
            sdp.split(eol).forEach { line -> if (line.startsWith("m=")) blocks += mutableListOf(line) else blocks.last() += line }
            return blocks.filter { it.isNotEmpty() }.joinToString(eol) { block ->
                val refused = if (block.firstOrNull()?.startsWith("m=video") == true) refusedVideoPayloads(block.joinToString(eol)).keys else emptySet()
                if (refused.isEmpty()) return@joinToString block.joinToString(eol)
                val mLine = block.first().split(' ').let { fields -> (fields.take(3) + fields.drop(3).filter { (it.toIntOrNull() ?: -1) !in refused }).joinToString(" ") }
                (listOf(mLine) + block.drop(1).filter { line ->
                    PAYLOAD_ATTRIBUTES.none { line.startsWith(it) && (line.removePrefix(it).substringBefore(' ').toIntOrNull() ?: -1) in refused }
                }).joinToString(eol)
            }
        }
    }
}
