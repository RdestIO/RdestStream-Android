package info.dvkr.screenstream.usbgrabber

// Pure code, no Android types, so it runs in plain JVM unit tests.

/**
 * A grabber capture size the user can prefer. Stored in AppSettings.usbGrabberResolution as [format]
 * ("800x600"); the empty string there means automatic and [parse] reads it as null.
 */
public data class UsbGrabberResolution(public val width: Int, public val height: Int) {

    /** The stored form: "WIDTHxHEIGHT". */
    public fun format(): String = "${width}x$height"

    override fun toString(): String = format()

    public companion object {
        private val PATTERN = Regex("""(\d{1,5})\s*[xX]\s*(\d{1,5})""")

        /** The size in [value] ("640x480"), or null - automatic - for an empty, malformed or non-positive one. */
        public fun parse(value: String?): UsbGrabberResolution? {
            val match = value?.trim()?.let { PATTERN.matchEntire(it) } ?: return null
            val width = match.groupValues[1].toInt()
            val height = match.groupValues[2].toInt()
            return if (width > 0 && height > 0) UsbGrabberResolution(width, height) else null
        }
    }
}

/**
 * What the attached grabber offers, read from its USB descriptors (see UsbGrabberSource.readResolutions).
 *
 * @property available the distinct MJPEG and uncompressed frame sizes, largest first.
 * @property automatic the size a stream opens with when no size is preferred, or the preferred one is not
 * offered; null when nothing usable is offered (the library then picks).
 */
public data class UsbGrabberResolutions(
    public val available: List<UsbGrabberResolution>,
    public val automatic: UsbGrabberResolution?
) {
    /** The size a stream would request with [preferred] set: the preferred size when offered, otherwise [automatic]. */
    public fun effective(preferred: UsbGrabberResolution?): UsbGrabberResolution? = preferred?.takeIf { it in available } ?: automatic
}
