package info.dvkr.screenstream.usbgrabber

/** Why [UsbGrabberSource.open] failed, or why an open grabber was lost. See [UsbGrabberSource.errorMessageRes]. */
public enum class UsbGrabberError { NO_DEVICE, CAMERA_PERMISSION_MISSING, USB_PERMISSION_DENIED, OPEN_FAILED, DISCONNECTED }

public class UsbGrabberException(public val error: UsbGrabberError, message: String? = null) : Exception(message ?: error.name)

/** What the grabber really delivers once open: the negotiated frame size and frame rate. */
public data class UsbGrabberFormat(public val width: Int, public val height: Int, public val fps: Int)
