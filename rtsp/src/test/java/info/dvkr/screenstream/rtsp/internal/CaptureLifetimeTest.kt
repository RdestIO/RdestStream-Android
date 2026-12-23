package info.dvkr.screenstream.rtsp.internal

import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.rtsp.internal.CaptureLifetime.Decision
import info.dvkr.screenstream.rtsp.internal.CaptureLifetime.Event
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The capture lifetime table (who keeps the capture alive: the stream, a local recording or both), one test per row,
 * and the classification of every stop reason the module receives or raises.
 */
class CaptureLifetimeTest {

    private val nothing = CaptureHolders.NONE
    private val streamOnly = CaptureHolders(stream = true, recording = false)
    private val recordingOnly = CaptureHolders(stream = false, recording = true)
    private val both = CaptureHolders(stream = true, recording = true)

    // Row 1: nothing -> start recording: record-only capture (consent or grabber, FGS, recorder), no network side.
    @Test
    fun recordingStartWithoutCaptureBringsTheCaptureUpForTheRecorderOnly() {
        assertEquals(Decision(startCapture = true, attachRecorder = true), CaptureLifetime.decide(nothing, Event.StartRecording))
    }

    // Row 2: nothing -> start stream: as before.
    @Test
    fun streamStartWithoutCaptureIsTheOldStart() {
        assertEquals(Decision(startCapture = true, attachStream = true), CaptureLifetime.decide(nothing, Event.StartStream))
    }

    // Row 3: recording only -> start stream: joins the running capture, no consent, no second VirtualDisplay.
    @Test
    fun streamStartJoinsARecordOnlyCapture() {
        assertEquals(Decision(attachStream = true), CaptureLifetime.decide(recordingOnly, Event.StartStream))
    }

    // Row 4: recording only -> stop recording: file closed, capture and FGS released.
    @Test
    fun recordingStopWithoutStreamReleasesEverything() {
        assertEquals(Decision(detachRecorder = true, releaseCapture = true), CaptureLifetime.decide(recordingOnly, Event.StopRecording))
    }

    // Row 5: stream -> start recording: the recorder joins, no consent.
    @Test
    fun recordingStartJoinsARunningStream() {
        assertEquals(Decision(attachRecorder = true), CaptureLifetime.decide(streamOnly, Event.StartRecording))
    }

    // Row 6: stream + recording -> stop stream: network side and stream encoder only.
    @Test
    fun streamStopKeepsTheRecording() {
        assertEquals(Decision(detachStream = true), CaptureLifetime.decide(both, Event.Stop(StopScope.STREAM)))
    }

    // Row 7: stream + recording -> stop recording: file closed, the stream goes on.
    @Test
    fun recordingStopKeepsTheStream() {
        assertEquals(Decision(detachRecorder = true), CaptureLifetime.decide(both, Event.StopRecording))
    }

    // Row 8: any state with a recording -> capture lost: both end, file closed as CAPTURE_LOST.
    @Test
    fun captureLossEndsBothAndClosesTheFile() {
        assertEquals(
            Decision(detachStream = true, detachRecorder = true, recordingError = RecordingError.CAPTURE_LOST, releaseCapture = true),
            CaptureLifetime.decide(both, Event.Stop(StopScope.CAPTURE))
        )
        assertEquals(
            Decision(detachRecorder = true, recordingError = RecordingError.CAPTURE_LOST, releaseCapture = true),
            CaptureLifetime.decide(recordingOnly, Event.Stop(StopScope.CAPTURE))
        )
        assertEquals(Decision(detachStream = true, releaseCapture = true), CaptureLifetime.decide(streamOnly, Event.Stop(StopScope.CAPTURE)))
    }

    @Test
    fun streamStopWithoutRecordingIsTheOldFullStop() {
        assertEquals(Decision(detachStream = true, releaseCapture = true), CaptureLifetime.decide(streamOnly, Event.Stop(StopScope.STREAM)))
        // stopStream with nothing running still clears everything, as before.
        assertEquals(Decision(releaseCapture = true), CaptureLifetime.decide(nothing, Event.Stop(StopScope.STREAM)))
        assertEquals(Decision(releaseCapture = true), CaptureLifetime.decide(nothing, Event.Stop(StopScope.CAPTURE)))
    }

    @Test
    fun aStreamStopLeavesARecordOnlyCaptureAlone() {
        assertEquals(Decision.NOTHING, CaptureLifetime.decide(recordingOnly, Event.Stop(StopScope.STREAM)))
    }

    @Test
    fun theRecordersOwnEndNeverStopsTheStream() {
        assertEquals(Decision(detachRecorder = true), CaptureLifetime.decide(both, Event.RecordingEnded))
        assertEquals(Decision(detachRecorder = true, releaseCapture = true), CaptureLifetime.decide(recordingOnly, Event.RecordingEnded))
        assertEquals(Decision.NOTHING, CaptureLifetime.decide(streamOnly, Event.RecordingEnded))
    }

    @Test
    fun repeatedStartsAndStrayStopsChangeNothing() {
        assertEquals(Decision.NOTHING, CaptureLifetime.decide(streamOnly, Event.StartStream))
        assertEquals(Decision.NOTHING, CaptureLifetime.decide(both, Event.StartStream))
        assertEquals(Decision.NOTHING, CaptureLifetime.decide(recordingOnly, Event.StartRecording))
        assertEquals(Decision.NOTHING, CaptureLifetime.decide(both, Event.StartRecording))
        assertEquals(Decision.NOTHING, CaptureLifetime.decide(streamOnly, Event.StopRecording))
        assertEquals(Decision.NOTHING, CaptureLifetime.decide(nothing, Event.StopRecording))
    }

    // "Stream only": every reason the app passes, and the module's network, configuration and stream-encoder stops.
    @Test
    fun streamOnlyReasons() {
        listOf(
            null, // DiscoverAddress without an interface / failing
            "OverlayService", "User action: Button", "TileActionService.onClick", "RtspModuleService. User action: Notification",
            "UsbGrabberPreview", "remote", "remote-revoked", "PairingViewModel.unpair", "OverlayServiceMicToggle",
            "RtspClientPermanent", "RtspClientDisconnect", "RtspClientError", "RtspServerError", "ModeChanged",
            "StartProjectionInvalidRtspUrl", "UsbGrabberInvalidRtspUrl", "ScreenOff", "ConfigurationChange", "RecoverError",
            "InternalError", "StartProjectionInterrupted", "ProjectionAcquireRejected", "AudioStartBlocked",
            "StartProjectionFailed", "UsbGrabberNotReady", "anything new"
        ).forEach { reason -> assertEquals(StopScope.STREAM, CaptureLifetime.scopeOf(reason), "reason=$reason") }
    }

    // "Capture loss": projection stopped, grabber lost, renderer input / capture resize failure, Destroy
    // (module stopped or changed), the event loop's own failure.
    @Test
    fun captureLossReasons() {
        listOf(
            "ProjectionCoordinator.onStop[generation=3]", "UsbGrabberLost", "CaptureFatal", "Destroy", "HandleMessageException"
        ).forEach { reason -> assertEquals(StopScope.CAPTURE, CaptureLifetime.scopeOf(reason), "reason=$reason") }
    }

    @Test
    fun captureSizeIsTheStreamsAloneAndTheSourcesWithARecording() {
        val source = 1080 to 2160
        val stream = 540 to 1080
        assertEquals(stream, CaptureLifetime.captureSize(recording = false, streamSize = stream, sourceSize = source))
        assertEquals(source, CaptureLifetime.captureSize(recording = true, streamSize = stream, sourceSize = source))
        assertEquals(source, CaptureLifetime.captureSize(recording = true, streamSize = null, sourceSize = source))
    }

    @Test
    fun resizePathKeepsTheStreamsRotationAndRecreatesForARecordingBelowApi34() {
        listOf(24, 30, 33, 34, 35).forEach { sdk ->
            assertEquals(CaptureResizePath.SWAP_SURFACE, CaptureLifetime.resizePath(sdk, streamOnly = true), "sdk=$sdk")
        }
        listOf(26, 30, 33).forEach { sdk ->
            assertEquals(CaptureResizePath.RECREATE, CaptureLifetime.resizePath(sdk, streamOnly = false), "sdk=$sdk")
        }
        listOf(34, 35, 36).forEach { sdk ->
            assertEquals(CaptureResizePath.SWAP_SURFACE, CaptureLifetime.resizePath(sdk, streamOnly = false), "sdk=$sdk")
        }
    }

    @Test
    fun microphoneNeedsThePermissionAndFromApi30TheServiceType() {
        assertEquals(true, CaptureLifetime.recordingMicAllowed(recordAudioGranted = true, sdkInt = 30, foregroundServiceHasMicrophone = true))
        assertEquals(false, CaptureLifetime.recordingMicAllowed(recordAudioGranted = true, sdkInt = 30, foregroundServiceHasMicrophone = false))
        assertEquals(false, CaptureLifetime.recordingMicAllowed(recordAudioGranted = false, sdkInt = 30, foregroundServiceHasMicrophone = true))
        assertEquals(true, CaptureLifetime.recordingMicAllowed(recordAudioGranted = true, sdkInt = 29, foregroundServiceHasMicrophone = false))
        assertEquals(false, CaptureLifetime.recordingMicAllowed(recordAudioGranted = false, sdkInt = 26, foregroundServiceHasMicrophone = false))
    }

    @Test
    fun recordingIsSilentUnlessTheModulesMicIsOn() {
        assertEquals(false, CaptureLifetime.recordingMicMuted(enableMic = true, muteMic = false))
        assertEquals(true, CaptureLifetime.recordingMicMuted(enableMic = true, muteMic = true))
        assertEquals(true, CaptureLifetime.recordingMicMuted(enableMic = false, muteMic = false))
    }

    @Test
    fun recordingFpsIsThirtyOrTheGrabbersLowerRate() {
        assertEquals(30, CaptureLifetime.recordingFps(null))
        assertEquals(30, CaptureLifetime.recordingFps(0))
        assertEquals(30, CaptureLifetime.recordingFps(60))
        assertEquals(30, CaptureLifetime.recordingFps(30))
        assertEquals(25, CaptureLifetime.recordingFps(25))
    }
}
