package info.dvkr.screenstream.rtsp

import info.dvkr.screenstream.rtsp.ui.RtspClientStatus
import info.dvkr.screenstream.rtsp.ui.RtspError
import info.dvkr.screenstream.usbgrabber.UsbGrabberError
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The JVM gate on [RtspStreamingModule.mapStreamState] - `streamStateFlow` itself has none, because a
 * single value out of it needs the Android service, a live HandlerThread and a MediaProjection.
 *
 * What the mapping is FOR: `app/.../ui/tabs/stream/StreamTabContent.kt:79-80` is the floating button's
 * auto-start route. It waits for the first state that is not CONNECTING and starts the stream only when
 * that state is IDLE, so every value this function returns other than IDLE consumes the overlay request
 * silently. That is why a `ClientError` - which the service's own start gates (`errorBlocks` in
 * `buildViewState`, `blockedByError` in the `StartStream` arm) deliberately do NOT treat as blocking -
 * must not map to ERROR: after a permanent give-up it lingers in `RtspState.error` until the next manual
 * Start, and mapping it to ERROR made the floating button dead for the rest of the session.
 */
class RtspStreamStateMappingTest {

    private fun map(
        isStreaming: Boolean = false,
        isBusy: Boolean = false,
        waitingCastPermission: Boolean = false,
        startAttemptId: String? = null,
        clientStatus: RtspClientStatus = RtspClientStatus.IDLE,
        error: RtspError? = null
    ): RtspStreamState = RtspStreamingModule.mapStreamState(
        isStreaming = isStreaming,
        isBusy = isBusy,
        waitingCastPermission = waitingCastPermission,
        startAttemptId = startAttemptId,
        clientStatus = clientStatus,
        error = error
    )

    @Test
    fun aClientErrorOnAnIdleStateMapsToIdleSoTheOverlayCanRestart() {
        // The exact post-give-up shape: stopStream is done, status stayed ERROR, currentError is the
        // episode's ClientError, nothing is busy.
        assertEquals(
            RtspStreamState.IDLE,
            map(clientStatus = RtspClientStatus.ERROR, error = RtspError.ClientError.Failed("read timed out")),
            "a permanent give-up leaves a ClientError in state.error until the next manual Start; mapping " +
                    "it to ERROR makes StreamTabContent consume the overlay auto-start instead of starting"
        )
    }

    @Test
    fun everyClientErrorSubclassIsNonBlocking() {
        listOf(
            RtspError.ClientError.Failed("TLS error"),
            RtspError.ClientError.AccessDenied(),
            RtspError.ClientError.NoCredentialsError(),
            RtspError.ClientError.AuthError()
        ).forEach { error ->
            assertEquals(RtspStreamState.IDLE, map(error = error), "$error must not block the auto-start route")
        }
    }

    @Test
    fun aBlockingErrorMapsToError() {
        assertEquals(RtspStreamState.ERROR, map(error = RtspError.UnknownError(IllegalStateException("boom"))))
        assertEquals(RtspStreamState.ERROR, map(error = RtspError.VideoCodecError(null)))
        assertEquals(RtspStreamState.ERROR, map(error = RtspError.LocalNetworkPermissionRequired()))
        assertEquals(RtspStreamState.ERROR, map(error = RtspError.NotificationPermissionRequired()))
        assertEquals(RtspStreamState.ERROR, map(error = RtspError.AudioPermissionRequired()))
        // A lost or unopenable USB grabber blocks too: an auto-start would only fail again on the same device.
        assertEquals(RtspStreamState.ERROR, map(error = RtspError.UsbGrabberFailure(UsbGrabberError.DISCONNECTED, id = 0)))
        // A blocking error outranks a live session, exactly as before: errorBlocks makes isBusy true too.
        assertEquals(RtspStreamState.ERROR, map(isStreaming = true, error = RtspError.UnknownError(null)))
    }

    @Test
    fun streamingWinsOverTheClientErrorAndOverTheBusyArm() {
        assertEquals(RtspStreamState.STREAMING, map(isStreaming = true))
        assertEquals(RtspStreamState.STREAMING, map(isStreaming = true, isBusy = true))
        assertEquals(
            RtspStreamState.STREAMING,
            map(isStreaming = true, clientStatus = RtspClientStatus.RECONNECTING),
            "the spec's RECONNECTING invariant: an episode in flight keeps isStreaming == true, so the " +
                    "overlay never auto-starts on top of a reconnect"
        )
        assertEquals(
            RtspStreamState.STREAMING,
            map(isStreaming = true, error = RtspError.ClientError.Failed("transient")),
            "a non-blocking error must not hide a live session"
        )
    }

    @Test
    fun startingAndReconnectingMapToConnecting() {
        assertEquals(RtspStreamState.CONNECTING, map(clientStatus = RtspClientStatus.STARTING))
        assertEquals(
            RtspStreamState.CONNECTING,
            map(clientStatus = RtspClientStatus.RECONNECTING),
            "a RECONNECTING episode that lost its session must not read as IDLE and invite an auto-start"
        )
    }

    @Test
    fun theStartupHandshakeMapsToConnecting() {
        assertEquals(RtspStreamState.CONNECTING, map(isBusy = true))
        assertEquals(RtspStreamState.CONNECTING, map(waitingCastPermission = true))
        assertEquals(RtspStreamState.CONNECTING, map(startAttemptId = "attempt-1"))
    }

    @Test
    fun aQuietIdleStateMapsToIdle() {
        assertEquals(RtspStreamState.IDLE, map())
        assertEquals(RtspStreamState.IDLE, map(clientStatus = RtspClientStatus.ACTIVE))
    }
}
