package info.dvkr.screenstream.usbgrabber

import kotlin.math.max
import kotlin.math.min

// Pure code, no Android types, so it runs in plain JVM unit tests.

/** How the on-screen preview puts the grabber's picture into a frame of another shape. */
public enum class UsbGrabberPreviewScale {
    /** The whole picture, black bars where the shapes differ. */
    FIT,

    /** The whole frame covered, the picture's overflow cut off. */
    FILL
}

/** A width and a height, in whatever unit the frame was given in. */
public data class UsbGrabberPreviewSize(public val width: Float, public val height: Float)

/**
 * The size of a [pictureWidth] x [pictureHeight] picture shown in a [frameWidth] x [frameHeight] frame with [scale]:
 * its own aspect ratio kept, centred by the caller. FIT is never larger than the frame, FILL never smaller (and
 * larger in one direction when the shapes differ). A picture without a usable size fills the frame.
 */
public fun usbGrabberPreviewSize(
    frameWidth: Float, frameHeight: Float, pictureWidth: Int, pictureHeight: Int, scale: UsbGrabberPreviewScale
): UsbGrabberPreviewSize {
    val width = frameWidth.coerceAtLeast(0F)
    val height = frameHeight.coerceAtLeast(0F)
    if (width == 0F || height == 0F || pictureWidth <= 0 || pictureHeight <= 0) return UsbGrabberPreviewSize(width, height)
    val widthFactor = width / pictureWidth
    val heightFactor = height / pictureHeight
    val factor = when (scale) {
        UsbGrabberPreviewScale.FIT -> min(widthFactor, heightFactor)
        UsbGrabberPreviewScale.FILL -> max(widthFactor, heightFactor)
    }
    // The side the factor came from is the frame's exactly (no float drift into a one-pixel gap or overflow).
    return when (factor) {
        widthFactor -> UsbGrabberPreviewSize(width, pictureHeight * factor)
        else -> UsbGrabberPreviewSize(pictureWidth * factor, height)
    }
}
