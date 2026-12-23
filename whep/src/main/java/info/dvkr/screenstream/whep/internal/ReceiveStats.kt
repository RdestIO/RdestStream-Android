package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepEvent
import org.webrtc.RTCStats

/** The `inbound-rtp` numbers of one stats report; counters are cumulative, [codec] is the RTP name ("H264"). [packetsLost]: video only. */
internal class ReceiveSample(
    val atMs: Long,
    val codec: String?,
    val decoder: String?,
    val powerEfficient: Boolean?,
    val width: Int,
    val height: Int,
    val framesReceived: Long,
    val framesDecoded: Long,
    val framesDropped: Long,
    val bytesReceived: Long,
    val audioPackets: Long,
    val packetsLost: Long = 0
) {
    companion object {
        fun of(atMs: Long, stats: Map<String, RTCStats>): ReceiveSample {
            fun inbound(kind: String): Map<String, Any?> =
                stats.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == kind }?.members.orEmpty()

            val video = inbound("video")
            val audio = inbound("audio")
            fun Map<String, Any?>.long(key: String): Long = (this[key] as? Number)?.toLong() ?: 0L
            return ReceiveSample(
                atMs = atMs,
                codec = (video["codecId"] as? String)?.let { stats[it]?.members?.get("mimeType") as? String }?.substringAfter('/'),
                decoder = video["decoderImplementation"] as? String,
                powerEfficient = video["powerEfficientDecoder"] as? Boolean,
                width = video.long("frameWidth").toInt(),
                height = video.long("frameHeight").toInt(),
                framesReceived = video.long("framesReceived"),
                framesDecoded = video.long("framesDecoded"),
                framesDropped = video.long("framesDropped"),
                bytesReceived = video.long("bytesReceived"),
                audioPackets = audio.long("packetsReceived"),
                packetsLost = video.long("packetsLost")
            )
        }
    }
}

/**
 * Turns the samples of one attempt into events: [WhepEvent.Playing] on the first decoded frame and on every size
 * change, [WhepEvent.AudioReceived] once audio packets arrive, [WhepEvent.CannotDecode] (which ends the attempt) for a
 * decoder [policy] refuses once its kind is known, or one [health] finds missing or overloaded. Without [judgesDecoding]
 * (the grid, which judges the whole page) [health] is not asked.
 */
internal class ReceiveMonitor(
    private val attempt: Long,
    private val health: DecodeHealth = DecodeHealth(),
    private val policy: CodecPolicy = CodecPolicy(CodecPolicy.SOFTWARE_TOO_SLOW),
    private val judgesDecoding: Boolean = true
) {
    private var width = 0
    private var height = 0
    private var audioReported = false
    private var decoderJudged = false

    fun next(sample: ReceiveSample): List<WhepEvent> {
        val events = mutableListOf<WhepEvent>()
        if (sample.audioPackets > 0 && !audioReported) {
            audioReported = true
            events += WhepEvent.AudioReceived(attempt)
        }
        if (sample.framesDecoded > 0 && sample.width > 0 && sample.height > 0 && (sample.width != width || sample.height != height)) {
            width = sample.width
            height = sample.height
            events += WhepEvent.Playing(attempt, width, height)
        }
        val codec = sample.codec?.let(CodecNames::display)
        if (codec != null && !decoderJudged) {
            val kind = DecoderKind.of(sample.decoder, sample.powerEfficient)
            if (kind != DecoderKind.UNKNOWN) {
                decoderJudged = true
                if (!policy.accepts(codec, kind)) return events + WhepEvent.CannotDecode(attempt, codec, overloaded = false)
            }
        }
        if (judgesDecoding) when (health.sample(sample.atMs, sample.framesReceived, sample.framesDecoded)) {
            DecodeVerdict.NO_DECODER -> events += WhepEvent.CannotDecode(attempt, codec, overloaded = false)
            DecodeVerdict.OVERLOADED -> events += WhepEvent.CannotDecode(attempt, codec, overloaded = true)
            DecodeVerdict.OK -> Unit
        }
        return events
    }
}

/** Holds [WhepEvent.Playing] back while no attached surface shows the picture, and lets the latest one out when one does. */
internal class PictureGate {
    private var surfaces = 0
    private var held: WhepEvent.Playing? = null

    fun playing(event: WhepEvent.Playing): WhepEvent.Playing? {
        if (surfaces > 0) return event
        held = event
        return null
    }

    fun surfaces(count: Int): WhepEvent.Playing? {
        surfaces = count
        if (count == 0) return null
        return held.also { held = null }
    }
}
