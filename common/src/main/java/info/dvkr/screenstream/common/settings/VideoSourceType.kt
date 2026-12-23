package info.dvkr.screenstream.common.settings

/**
 * What a stream shows: the device screen (MediaProjection) or a USB video grabber (:usbgrabber).
 * One stream, one source. Stored by [name] under [AppSettings.Key.VIDEO_SOURCE]; read when a stream starts.
 */
public enum class VideoSourceType { SCREEN, USB_GRABBER }
