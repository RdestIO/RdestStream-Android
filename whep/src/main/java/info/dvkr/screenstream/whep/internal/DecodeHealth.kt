package info.dvkr.screenstream.whep.internal

internal enum class DecodeVerdict { OK, NO_DECODER, OVERLOADED }

/**
 * Judges the decoder from cumulative `inbound-rtp` video counters. An interval counts only while at least
 * [minReceivedFps] frames per second arrive. [DecodeVerdict.NO_DECODER]: no frame decoded in such intervals for
 * [noDecodeMs]. [DecodeVerdict.OVERLOADED]: fewer than [overloadRatio] of the arriving frames decoded in every such
 * interval for [windowMs]. Thresholds: task 0, D3.
 */
internal class DecodeHealth(
    private val windowMs: Long = 10_000,
    private val noDecodeMs: Long = 6_000,
    private val minReceivedFps: Double = 5.0,
    private val overloadRatio: Double = 0.5
) {
    private var lastAtMs = 0L
    private var lastReceived = 0L
    private var lastDecoded = 0L
    private var hasLast = false
    private var noDecodeSinceMs: Long? = null
    private var overloadSinceMs: Long? = null

    fun sample(atMs: Long, received: Long, decoded: Long): DecodeVerdict {
        val previousAtMs = lastAtMs
        val receivedFrames = received - lastReceived
        val decodedFrames = decoded - lastDecoded
        val counted = hasLast && atMs > previousAtMs
        lastAtMs = atMs
        lastReceived = received
        lastDecoded = decoded
        hasLast = true
        if (!counted) return DecodeVerdict.OK

        val seconds = (atMs - previousAtMs) / 1_000.0
        val arriving = receivedFrames / seconds >= minReceivedFps
        noDecodeSinceMs = if (arriving && decodedFrames <= 0) noDecodeSinceMs ?: previousAtMs else null
        overloadSinceMs = if (arriving && decodedFrames < overloadRatio * receivedFrames) overloadSinceMs ?: previousAtMs else null

        return when {
            noDecodeSinceMs?.let { atMs - it >= noDecodeMs } == true -> DecodeVerdict.NO_DECODER
            overloadSinceMs?.let { atMs - it >= windowMs } == true -> DecodeVerdict.OVERLOADED
            else -> DecodeVerdict.OK
        }
    }
}
