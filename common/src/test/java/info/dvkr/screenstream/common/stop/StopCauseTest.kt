package info.dvkr.screenstream.common.stop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StopCauseTest {

    private fun assertCause(expected: StopCause, reason: String?) {
        assertEquals(expected, StopCauses.explicit(reason), "explicit(${reason?.let { "\"$it\"" }})")
        assertEquals(expected, StopCauses.classify(reason), "classify(${reason?.let { "\"$it\"" }})")
    }

    @Test
    fun wireCodesMatchTheServerContract() {
        assertEquals(
            listOf("device_stop", "panel_stop", "system_stop", "usb_grabber_lost", "device_error", null),
            listOf(
                StopCause.DEVICE_STOP, StopCause.PANEL_STOP, StopCause.SYSTEM_STOP,
                StopCause.USB_GRABBER_LOST, StopCause.DEVICE_ERROR, StopCause.NOT_REPORTED
            ).map { it.wire }
        )
        assertEquals(6, StopCause.entries.size)
    }

    @Test
    fun notReported() {
        assertCause(StopCause.NOT_REPORTED, "remote-revoked")
        assertCause(StopCause.NOT_REPORTED, "OverlayServiceMicToggle")
        assertCause(StopCause.NOT_REPORTED, "RecoverError")
    }

    @Test
    fun panelStop() {
        assertCause(StopCause.PANEL_STOP, "remote")
    }

    @Test
    fun systemStop() {
        assertCause(StopCause.SYSTEM_STOP, "ProjectionCoordinator.onStop[g=3]")
        assertCause(StopCause.SYSTEM_STOP, "ProjectionCoordinator.onStop[generation=12]")
        assertCause(StopCause.SYSTEM_STOP, "ScreenOff")
    }

    @Test
    fun usbGrabberLost() {
        assertCause(StopCause.USB_GRABBER_LOST, "UsbGrabberLost")
    }

    @Test
    fun deviceStop() {
        assertCause(StopCause.DEVICE_STOP, "User action: Button")
        assertCause(StopCause.DEVICE_STOP, "RtspModuleService. User action: Notification")
        assertCause(StopCause.DEVICE_STOP, "WebRtcModuleService. User action: Notification")
        assertCause(StopCause.DEVICE_STOP, "OverlayService")
        assertCause(StopCause.DEVICE_STOP, "TileActionService.onClick")
        assertCause(StopCause.DEVICE_STOP, "UsbGrabberPreview")
        assertCause(StopCause.DEVICE_STOP, "PairingViewModel.unpair")
        assertCause(StopCause.DEVICE_STOP, "Destroy")
        assertCause(StopCause.DEVICE_STOP, "ModeChanged")
        assertCause(StopCause.DEVICE_STOP, "ConfigurationChange")
    }

    @Test
    fun deviceError() {
        assertCause(StopCause.DEVICE_ERROR, null)
        assertCause(StopCause.DEVICE_ERROR, "CaptureFatal")
        assertCause(StopCause.DEVICE_ERROR, "PublisherPermanent")
        assertCause(StopCause.DEVICE_ERROR, "RtspClientPermanent")
        assertCause(StopCause.DEVICE_ERROR, "RtspClientDisconnect")
        assertCause(StopCause.DEVICE_ERROR, "RtspClientError")
        assertCause(StopCause.DEVICE_ERROR, "RtspServerError")
        assertCause(StopCause.DEVICE_ERROR, "HandleMessageException")
        assertCause(StopCause.DEVICE_ERROR, "InternalError")
        assertCause(StopCause.DEVICE_ERROR, "ProjectionAcquireRejected")
        assertCause(StopCause.DEVICE_ERROR, "AudioStartBlocked")
    }

    @Test
    fun deviceErrorPrefixes() {
        assertCause(StopCause.DEVICE_ERROR, "StartProjectionFailed")
        assertCause(StopCause.DEVICE_ERROR, "StartProjectionInterrupted")
        assertCause(StopCause.DEVICE_ERROR, "StartProjectionInvalidRtspUrl")
        assertCause(StopCause.DEVICE_ERROR, "UsbGrabberOpenFailed")
        assertCause(StopCause.DEVICE_ERROR, "UsbGrabberNotReady")
        assertCause(StopCause.DEVICE_ERROR, "UsbGrabberInvalidRtspUrl")
        assertCause(StopCause.DEVICE_ERROR, "UsbGrabberForegroundFailed")
        assertCause(StopCause.DEVICE_ERROR, "UsbGrabberWhipConfigMissing")
        assertCause(StopCause.DEVICE_ERROR, "UsbGrabberCaptureFailed")
        assertCause(StopCause.DEVICE_ERROR, "UsbGrabberPublisherFailed")
    }

    @Test
    fun exactMatchesAreNotPrefixes() {
        // "OverlayService" must not swallow "OverlayServiceMicToggle", and the UsbGrabber prefix must not
        // swallow the two exact UsbGrabber reasons.
        assertCause(StopCause.NOT_REPORTED, "OverlayServiceMicToggle")
        assertCause(StopCause.USB_GRABBER_LOST, "UsbGrabberLost")
        assertCause(StopCause.DEVICE_STOP, "UsbGrabberPreview")
        assertNull(StopCauses.explicit("remoteX"))
        assertNull(StopCauses.explicit("ScreenOffX"))
    }

    @Test
    fun unknownReasonHasNoExplicitCauseAndClassifiesAsDeviceStop() {
        assertNull(StopCauses.explicit("whatever"))
        assertEquals(StopCause.DEVICE_STOP, StopCauses.classify("whatever"))
        assertNull(StopCauses.explicit(""))
        assertEquals(StopCause.DEVICE_STOP, StopCauses.classify(""))
    }
}
