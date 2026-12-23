package info.dvkr.screenstream.whep.internal

internal enum class DecoderKind {
    HARDWARE, SOFTWARE, UNKNOWN;

    companion object {
        private val SOFTWARE_NAMES = listOf("libvpx", "dav1d", "libaom", "FFmpeg", "c2.android.", "OMX.google.")
        private val HARDWARE_NAMES = listOf("MediaCodec", "c2.", "OMX.")

        /**
         * From the `inbound-rtp` stats `powerEfficientDecoder` and `decoderImplementation`, both reported from the first
         * decoded frame (task 0, D9). The flag decides when present; the name only without it.
         */
        fun of(implementation: String?, powerEfficient: Boolean?): DecoderKind {
            if (powerEfficient != null) return if (powerEfficient) HARDWARE else SOFTWARE
            val name = implementation?.trim().orEmpty()
            return when {
                SOFTWARE_NAMES.any { name.startsWith(it, ignoreCase = true) } -> SOFTWARE
                HARDWARE_NAMES.any { name.startsWith(it, ignoreCase = true) } -> HARDWARE
                else -> UNKNOWN
            }
        }
    }
}
