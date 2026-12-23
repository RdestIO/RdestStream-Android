package info.dvkr.screenstream.usbgrabber

// Pure code, no Android and no UVCAndroid types, so it runs in plain JVM unit tests.

/**
 * UVC frame descriptor subtypes - the values UVCAndroid's `Size.type` carries. They equal
 * UVCCamera.UVC_VS_FRAME_UNCOMPRESSED / UVC_VS_FRAME_MJPEG (NOT UVCCamera.FRAME_FORMAT_MJPEG, which is 1),
 * copied here because touching UVCCamera runs its static initializer, which loads the native libraries.
 */
internal const val FRAME_TYPE_UNCOMPRESSED: Int = 0x05
internal const val FRAME_TYPE_MJPEG: Int = 0x07

// The picture comes from analog video: PAL is 720x576, NTSC 720x480. A bigger mode (an HDMI grabber, a
// webcam) is not sharper for this product, it only costs CPU on the MJPEG decode and uplink on GSM.
// 800x600 and not 720x576: some CVBS grabbers (18ec:9186) digitize to 800x600 and their smaller modes
// are a top-left crop of that picture, not a scaled copy.
internal const val MAX_FRAME_WIDTH: Int = 800
internal const val MAX_FRAME_HEIGHT: Int = 600

// Up to 60: the on-screen preview is used to fly FPV, and a faster capture shortens the wait for each frame. The
// streams are not affected by it - both modules encode at min(their own fps setting, the grabber's rate).
internal const val MAX_FPS: Int = 60

/** One frame size a UVC device advertises: its frame subtype and every frame rate offered for it (fps). */
internal data class UvcFrameSize(val frameType: Int, val width: Int, val height: Int, val fps: List<Int>)

/** The mode to request: one frame size at one frame rate. */
internal data class UvcMode(val frameType: Int, val width: Int, val height: Int, val fps: Int)

/**
 * Picks the mode to open the grabber with: MJPEG over uncompressed (USB 2.0 cannot carry uncompressed SD
 * video at full rate, and most grabbers offer YUYV only at small sizes), the largest area that fits in
 * [MAX_FRAME_WIDTH] x [MAX_FRAME_HEIGHT], and the highest frame rate up to [MAX_FPS].
 *
 * When nothing fits, the smallest larger mode is used (MJPEG first again) - a device that offers only big
 * modes still works. Returns null when no MJPEG or uncompressed mode with a usable rate exists; the caller
 * then lets the library pick.
 *
 * A [preferred] size (the user's choice) that the device offers exactly wins over all of that, the cap
 * included - MJPEG first, then uncompressed, at the same frame rate rule. One it does not offer is ignored.
 */
internal fun chooseFormat(sizes: List<UvcFrameSize>, preferred: UsbGrabberResolution? = null): UvcMode? {
    val usable = sizes.filter { it.isUsable() }
    val chosen = preferred?.let { wanted -> usable.filter { it.width == wanted.width && it.height == wanted.height } }
        ?.let { exact -> exact.largest(FRAME_TYPE_MJPEG) ?: exact.largest(FRAME_TYPE_UNCOMPRESSED) }
        ?: automaticSize(usable)
        ?: return null
    return UvcMode(chosen.frameType, chosen.width, chosen.height, chosen.bestFps())
}

/** The sizes worth offering for [chooseFormat]'s `preferred`, and what it picks without one. */
internal fun resolutionsOf(sizes: List<UvcFrameSize>): UsbGrabberResolutions {
    val available = sizes.filter { it.isUsable() }
        .map { UsbGrabberResolution(it.width, it.height) }
        .distinct()
        .sortedWith(compareByDescending<UsbGrabberResolution> { it.width.toLong() * it.height }.thenByDescending { it.width })
    return UsbGrabberResolutions(available, chooseFormat(sizes)?.let { UsbGrabberResolution(it.width, it.height) })
}

private fun automaticSize(usable: List<UvcFrameSize>): UvcFrameSize? {
    val (fitting, oversized) = usable.partition { it.width <= MAX_FRAME_WIDTH && it.height <= MAX_FRAME_HEIGHT }
    return fitting.largest(FRAME_TYPE_MJPEG)
        ?: fitting.largest(FRAME_TYPE_UNCOMPRESSED)
        ?: oversized.smallest(FRAME_TYPE_MJPEG)
        ?: oversized.smallest(FRAME_TYPE_UNCOMPRESSED)
}

private fun UvcFrameSize.isUsable(): Boolean =
    (frameType == FRAME_TYPE_MJPEG || frameType == FRAME_TYPE_UNCOMPRESSED) && width > 0 && height > 0 && fps.any { it > 0 }

private val UvcFrameSize.area: Long
    get() = width.toLong() * height

/** The highest rate up to [MAX_FPS]; a size offered only above it gets the slowest rate it has. */
private fun UvcFrameSize.bestFps(): Int {
    val rates = fps.filter { it > 0 }
    return rates.filter { it <= MAX_FPS }.maxOrNull() ?: rates.min()
}

private fun List<UvcFrameSize>.largest(frameType: Int): UvcFrameSize? =
    filter { it.frameType == frameType }.maxWithOrNull(compareBy<UvcFrameSize> { it.area }.thenBy { it.bestFps() })

private fun List<UvcFrameSize>.smallest(frameType: Int): UvcFrameSize? =
    filter { it.frameType == frameType }.minWithOrNull(compareBy<UvcFrameSize> { it.area }.thenByDescending { it.bestFps() })

private const val DESCRIPTOR_TYPE_INTERFACE = 0x04
private const val DESCRIPTOR_TYPE_CS_INTERFACE = 0x24
private const val INTERFACE_CLASS_VIDEO = 0x0E
private const val INTERFACE_SUBCLASS_VIDEO_STREAMING = 0x02

// VS_FRAME_UNCOMPRESSED and VS_FRAME_MJPEG share one layout (UVC 1.1, 3.9.2.1 / MJPEG payload 3.1.1):
// bLength, bDescriptorType, bDescriptorSubtype, bFrameIndex, bmCapabilities, wWidth @5, wHeight @7,
// dwMinBitRate, dwMaxBitRate, dwMaxVideoFrameBufferSize, dwDefaultFrameInterval @21,
// bFrameIntervalType @25, then the intervals @26: bFrameIntervalType x dwFrameInterval (discrete), or
// dwMinFrameInterval, dwMaxFrameInterval, dwFrameIntervalStep when bFrameIntervalType is 0 (continuous).
private const val FRAME_DESCRIPTOR_MIN_LENGTH = 26
private const val FRAME_DESCRIPTOR_CONTINUOUS_LENGTH = 38

// Frame intervals are in 100 ns units.
private const val FRAME_INTERVAL_UNITS_PER_SECOND = 10_000_000L

/**
 * Reads the frame sizes from a device's raw USB descriptors (UsbDeviceConnection.getRawDescriptors(): the
 * device descriptor followed by the configuration descriptors), the same descriptors libuvc parses after
 * the camera is opened. Knowing them first lets the camera be opened ONCE, directly at the chosen mode.
 *
 * Only class-specific descriptors that follow a VideoStreaming interface descriptor count: the same
 * subtype numbers mean other things under VideoControl (5 is a Processing Unit) or Audio interfaces,
 * which MS2106-style grabbers also have. A malformed length ends the walk - what was read so far stands.
 */
internal fun parseUvcFrameSizes(descriptors: ByteArray): List<UvcFrameSize> {
    val sizes = mutableListOf<UvcFrameSize>()
    var inVideoStreaming = false
    var offset = 0
    while (offset + 2 <= descriptors.size) {
        val length = descriptors.u8(offset)
        if (length < 2 || offset + length > descriptors.size) break
        when (descriptors.u8(offset + 1)) {
            DESCRIPTOR_TYPE_INTERFACE -> inVideoStreaming = length >= 9 &&
                    descriptors.u8(offset + 5) == INTERFACE_CLASS_VIDEO &&
                    descriptors.u8(offset + 6) == INTERFACE_SUBCLASS_VIDEO_STREAMING

            DESCRIPTOR_TYPE_CS_INTERFACE -> if (inVideoStreaming && length >= FRAME_DESCRIPTOR_MIN_LENGTH) {
                val subtype = descriptors.u8(offset + 2)
                if (subtype == FRAME_TYPE_MJPEG || subtype == FRAME_TYPE_UNCOMPRESSED) {
                    sizes += descriptors.readFrameSize(offset, length, subtype)
                }
            }
        }
        offset += length
    }
    return sizes
}

private fun ByteArray.readFrameSize(offset: Int, length: Int, frameType: Int): UvcFrameSize {
    val intervalCount = u8(offset + 25)
    val intervals = if (intervalCount == 0) {
        if (length >= FRAME_DESCRIPTOR_CONTINUOUS_LENGTH) listOf(u32(offset + 26), u32(offset + 30)) else emptyList()
    } else {
        (0 until intervalCount).map { offset + 26 + 4 * it }.filter { it + 4 <= offset + length }.map { u32(it) }
    }
    val fps = (intervals + u32(offset + 21))
        .filter { it > 0 }
        .map { (FRAME_INTERVAL_UNITS_PER_SECOND / it).toInt() }
        .filter { it > 0 }
        .distinct()
        .sortedDescending()
    return UvcFrameSize(frameType, width = u16(offset + 5), height = u16(offset + 7), fps = fps)
}

private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF

private fun ByteArray.u16(index: Int): Int = u8(index) or (u8(index + 1) shl 8)

private fun ByteArray.u32(index: Int): Long =
    (u8(index).toLong()) or (u8(index + 1).toLong() shl 8) or (u8(index + 2).toLong() shl 16) or (u8(index + 3).toLong() shl 24)
