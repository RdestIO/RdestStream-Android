package info.dvkr.screenstream.webrtc.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import info.dvkr.screenstream.usbgrabber.UsbGrabberError
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import info.dvkr.screenstream.webrtc.R

@Immutable
internal enum class WebRtcConnectionStatus { IDLE, CONNECTING, LIVE, RECONNECTING, ERROR }

@Immutable
internal data class WebRtcState(
    val isBusy: Boolean = true,
    val whipUrl: String = "",
    val waitingCastPermission: Boolean = false,
    val startAttemptId: String? = null,
    val isStreaming: Boolean = false,
    // The capture is up, for the stream, a local recording or both. isStreaming is the network side only.
    val isCapturing: Boolean = false,
    // The pending start (startAttemptId) brings the capture up for a recording, not for a stream.
    val startForRecording: Boolean = false,
    val hasCachedCastPermission: Boolean = false,
    val audioTrackActive: Boolean = false,
    val connectionStatus: WebRtcConnectionStatus = WebRtcConnectionStatus.IDLE,
    val reconnectAttempt: Int = 0,
    val error: WebRtcError? = null
) {
    override fun toString(): String =
        "WebRtcState(busy=$isBusy wait=$waitingCastPermission start=$startAttemptId rec=$startForRecording str=$isStreaming " +
                "cap=$isCapturing status=$connectionStatus attempt=$reconnectAttempt err=$error)"
}

@Immutable
internal sealed class WebRtcError(@field:StringRes open val id: Int, override val message: String? = null) : Throwable() {
    internal class NotificationPermissionRequired : WebRtcError(R.string.webrtc_error_notification_permission_required)
    internal class ScreenCaptureStartBlocked(override val cause: Throwable?) : WebRtcError(R.string.webrtc_error_screen_capture_start_blocked)
    internal class ProjectionAcquireRejected(override val cause: Throwable?) : WebRtcError(R.string.webrtc_error_projection_acquire_rejected)
    internal class AudioPermissionRequired : WebRtcError(R.string.webrtc_error_audio_permission_required)
    internal class AudioStartBlocked(override val cause: Throwable?) : WebRtcError(R.string.webrtc_error_audio_start_blocked)
    internal class WhipConfigMissing : WebRtcError(R.string.webrtc_error_whip_config_missing)
    internal class WhipError(override val message: String?) : WebRtcError(R.string.webrtc_error_whip_failed)
    internal class ConnectionFailed(override val message: String?) : WebRtcError(R.string.webrtc_error_connection_failed)
    internal open class UnknownError(override val cause: Throwable?) : WebRtcError(R.string.webrtc_error_unspecified) {
        override fun toString(context: Context): String = context.getString(id) + " [${cause.toString()}]"
    }
    internal class VideoError(override val cause: Throwable?) : UnknownError(cause)
    // Not a startup-policy error on purpose: after re-plugging the grabber or granting a permission the
    // user needs the Retry button (and the notification's recover action) to clear it.
    internal class UsbGrabberFailure(val error: UsbGrabberError, override val cause: Throwable? = null) :
        WebRtcError(UsbGrabberSource.errorMessageRes(error), error.name)

    internal open fun toString(context: Context): String = if (id != 0) context.getString(id) else message ?: toString()
}

internal fun WebRtcError.isStartupPolicyError(): Boolean =
    this is WebRtcError.ScreenCaptureStartBlocked ||
            this is WebRtcError.ProjectionAcquireRejected ||
            this is WebRtcError.AudioPermissionRequired ||
            this is WebRtcError.AudioStartBlocked
