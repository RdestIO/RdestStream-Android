package info.dvkr.screenstream.common.stop

/**
 * Why a streaming session ended, as reported to the companion server. [wire] is the exact `reason` the
 * server accepts on `POST /api/v1/devices/me/stopped`; [NOT_REPORTED] ends a session without a report
 * (an internal restart, or a stop the server itself caused by revoking the device).
 */
public enum class StopCause(public val wire: String?) {
    DEVICE_STOP("device_stop"),
    PANEL_STOP("panel_stop"),
    SYSTEM_STOP("system_stop"),
    USB_GRABBER_LOST("usb_grabber_lost"),
    DEVICE_ERROR("device_error"),
    NOT_REPORTED(null)
}

/**
 * Maps the modules' raw stop reasons (the strings passed to `stopStream`) to a [StopCause].
 * Exact matches are checked before prefix/contains rules, so `"OverlayServiceMicToggle"` is not taken
 * for `"OverlayService"` and `"UsbGrabberLost"`/`"UsbGrabberPreview"` are not taken for the `UsbGrabber`
 * error prefix. `StopReasonCoverageTest` fails when a literal reason in the sources has no explicit cause.
 */
public object StopCauses {

    private val EXACT: Map<String, StopCause> = buildMap {
        listOf("remote-revoked", "OverlayServiceMicToggle", "RecoverError")
            .forEach { put(it, StopCause.NOT_REPORTED) }
        put("remote", StopCause.PANEL_STOP)
        put("ScreenOff", StopCause.SYSTEM_STOP)
        put("UsbGrabberLost", StopCause.USB_GRABBER_LOST)
        listOf(
            "OverlayService", "TileActionService.onClick", "UsbGrabberPreview", "PairingViewModel.unpair",
            "Destroy", "ModeChanged", "ConfigurationChange"
        ).forEach { put(it, StopCause.DEVICE_STOP) }
        listOf(
            "CaptureFatal", "PublisherPermanent", "RtspClientPermanent", "RtspClientDisconnect", "RtspClientError",
            "RtspServerError", "HandleMessageException", "InternalError", "ProjectionAcquireRejected", "AudioStartBlocked"
        ).forEach { put(it, StopCause.DEVICE_ERROR) }
    }

    /** The cause for a known reason, or `null` for one no rule covers. A `null` reason is an error stop. */
    public fun explicit(reason: String?): StopCause? {
        if (reason == null) return StopCause.DEVICE_ERROR
        EXACT[reason]?.let { return it }
        return when {
            reason.startsWith("ProjectionCoordinator.onStop") -> StopCause.SYSTEM_STOP
            reason.contains("User action:") -> StopCause.DEVICE_STOP
            reason.startsWith("StartProjection") || reason.startsWith("UsbGrabber") -> StopCause.DEVICE_ERROR
            else -> null
        }
    }

    public fun classify(reason: String?): StopCause = explicit(reason) ?: StopCause.DEVICE_STOP
}
