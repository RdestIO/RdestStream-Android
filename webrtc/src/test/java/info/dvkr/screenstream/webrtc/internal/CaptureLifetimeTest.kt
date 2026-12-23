package info.dvkr.screenstream.webrtc.internal

import info.dvkr.screenstream.webrtc.internal.CaptureLifetime.Capture
import info.dvkr.screenstream.webrtc.internal.CaptureLifetime.Effect
import info.dvkr.screenstream.webrtc.internal.CaptureLifetime.Event
import info.dvkr.screenstream.webrtc.internal.CaptureLifetime.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The transition table of spec "Capture lifetime" (one test per row, named after it) and the stop-reason
 * classification, for the WebRTC module.
 */
class CaptureLifetimeTest {

    private val nothing = State()
    private val startingStream = State(Capture.STARTING, stream = true)
    private val startingRecording = State(Capture.STARTING, recording = true)
    private val startingBoth = State(Capture.STARTING, stream = true, recording = true)
    private val streamOnly = State(Capture.UP, stream = true)
    private val recordingOnly = State(Capture.UP, recording = true)
    private val streamAndRecording = State(Capture.UP, stream = true, recording = true)

    private fun assertDecision(from: State, event: Event, state: State, vararg effects: Effect) {
        val decision = CaptureLifetime.reduce(from, event)
        assertEquals(state, decision.state, "state after $event from $from")
        assertEquals(effects.toList(), decision.effects, "effects of $event from $from")
    }

    // ---- the spec's table ----

    @Test
    fun row1_nothing_startRecording_startsACaptureOnlyAndAttachesTheRecorderOnceUp() {
        assertDecision(nothing, Event.START_RECORDING, startingRecording, Effect.START_CAPTURE)
        assertDecision(startingRecording, Event.CAPTURE_UP, recordingOnly, Effect.ATTACH_RECORDER)
    }

    @Test
    fun row2_nothing_startStream_isTheStreamStartOf180() {
        assertDecision(nothing, Event.START_STREAM, startingStream, Effect.START_CAPTURE)
        assertDecision(startingStream, Event.CAPTURE_UP, streamOnly)
    }

    @Test
    fun row3_recordingOnly_startStream_joinsTheCaptureWithoutConsentOrASecondVirtualDisplay() {
        assertDecision(recordingOnly, Event.START_STREAM, streamAndRecording, Effect.START_PUBLISHER)
    }

    @Test
    fun row4_recordingOnly_stopRecording_closesTheFileAndReleasesTheCapture() {
        assertDecision(recordingOnly, Event.STOP_RECORDING, nothing, Effect.STOP_RECORDER, Effect.RELEASE_CAPTURE)
    }

    @Test
    fun row5_stream_startRecording_joinsTheCaptureWithoutConsent() {
        // ATTACH_RECORDER puts the capture at full size; no START_CAPTURE, so no consent.
        assertDecision(streamOnly, Event.START_RECORDING, streamAndRecording, Effect.ATTACH_RECORDER)
    }

    @Test
    fun row6_streamAndRecording_stopStream_tearsDownTheNetworkSideOnly() {
        assertDecision(streamAndRecording, Event.STOP_STREAM, recordingOnly, Effect.STOP_PUBLISHER)
    }

    @Test
    fun row7_streamAndRecording_stopRecording_closesTheFileAndReturnsToTheStreamSize() {
        assertDecision(streamAndRecording, Event.STOP_RECORDING, streamOnly, Effect.STOP_RECORDER, Effect.CAPTURE_STREAM_SIZE)
    }

    @Test
    fun row8_anyStateWithRecording_captureLost_endsBothAndClosesTheFile() {
        assertDecision(recordingOnly, Event.CAPTURE_LOST, nothing, Effect.END_RECORDING_CAPTURE_LOST, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
        assertDecision(
            streamAndRecording, Event.CAPTURE_LOST, nothing, Effect.END_RECORDING_CAPTURE_LOST, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE
        )
        // A capture start that fails: nothing to finalize, the announced start is aborted.
        assertDecision(startingRecording, Event.CAPTURE_LOST, nothing, Effect.ABORT_RECORDING_START, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
        assertDecision(startingBoth, Event.CAPTURE_LOST, nothing, Effect.ABORT_RECORDING_START, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
    }

    // ---- without a recording: 1.8.0 ----

    @Test
    fun streamOnly_stopStreamAndCaptureLost_areTheFullTeardownOf180() {
        assertDecision(streamOnly, Event.STOP_STREAM, nothing, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
        assertDecision(streamOnly, Event.CAPTURE_LOST, nothing, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
        assertDecision(startingStream, Event.STOP_STREAM, nothing, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
        assertDecision(startingStream, Event.CAPTURE_LOST, nothing, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
    }

    @Test
    fun nothing_stops_stayIdempotentTeardowns() {
        assertDecision(nothing, Event.STOP_STREAM, nothing, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
        assertDecision(nothing, Event.CAPTURE_LOST, nothing, Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE)
        assertDecision(nothing, Event.STOP_RECORDING, nothing)
        assertDecision(nothing, Event.RECORDING_ENDED, nothing)
    }

    @Test
    fun aSecondStartOfTheSameKindChangesNothing() {
        assertDecision(streamOnly, Event.START_STREAM, streamOnly)
        assertDecision(startingStream, Event.START_STREAM, startingStream)
        assertDecision(startingRecording, Event.START_STREAM, startingRecording)
        assertDecision(startingRecording, Event.START_RECORDING, startingRecording)
    }

    @Test
    fun streamOnly_recordingEvents_doNothing() {
        assertDecision(streamOnly, Event.STOP_RECORDING, streamOnly)
        assertDecision(streamOnly, Event.RECORDING_ENDED, streamOnly)
    }

    // ---- the recorder ends on its own (RecordingController onEnded): never stops the stream ----

    @Test
    fun recordingEnded_withStream_detachesAndReturnsToTheStreamSize() {
        assertDecision(streamAndRecording, Event.RECORDING_ENDED, streamOnly, Effect.DETACH_RECORDER, Effect.CAPTURE_STREAM_SIZE)
    }

    @Test
    fun recordingEnded_withoutStream_releasesTheCapture() {
        assertDecision(recordingOnly, Event.RECORDING_ENDED, nothing, Effect.DETACH_RECORDER, Effect.RELEASE_CAPTURE)
    }

    @Test
    fun startRecording_whileTheEndedRecorderIsStillAttached_replacesIt() {
        assertDecision(recordingOnly, Event.START_RECORDING, recordingOnly, Effect.DETACH_RECORDER, Effect.ATTACH_RECORDER)
        assertDecision(streamAndRecording, Event.START_RECORDING, streamAndRecording, Effect.DETACH_RECORDER, Effect.ATTACH_RECORDER)
    }

    // ---- requests while a capture start is pending ----

    @Test
    fun startRecording_whileAStreamStartIsPending_joinsThatStart() {
        assertDecision(startingStream, Event.START_RECORDING, startingBoth, Effect.RECORD_WHEN_CAPTURED)
        assertDecision(startingBoth, Event.CAPTURE_UP, streamAndRecording, Effect.ATTACH_RECORDER)
    }

    @Test
    fun stopStream_whileAStartForBothIsPending_keepsTheStartForTheRecording() {
        assertDecision(startingBoth, Event.STOP_STREAM, startingRecording, Effect.STOP_PUBLISHER)
        assertDecision(startingRecording, Event.STOP_STREAM, startingRecording, Effect.STOP_PUBLISHER)
    }

    @Test
    fun stopRecording_whileAStartIsPending_abortsTheRecordingPart() {
        assertDecision(startingRecording, Event.STOP_RECORDING, nothing, Effect.ABORT_RECORDING_START, Effect.RELEASE_CAPTURE)
        assertDecision(startingBoth, Event.STOP_RECORDING, startingStream, Effect.ABORT_RECORDING_START)
        assertDecision(startingStream, Event.STOP_RECORDING, startingStream)
    }

    // ---- invariants ----

    @Test
    fun aStreamStopNeverEndsARecording() {
        listOf(startingRecording, startingBoth, recordingOnly, streamAndRecording).forEach { state ->
            val decision = CaptureLifetime.reduce(state, Event.STOP_STREAM)
            assertTrue(decision.state.recording, "STOP_STREAM from $state must keep the recording")
            assertTrue(
                decision.effects.none {
                    it in setOf(Effect.STOP_RECORDER, Effect.DETACH_RECORDER, Effect.END_RECORDING_CAPTURE_LOST, Effect.ABORT_RECORDING_START, Effect.RELEASE_CAPTURE)
                },
                "STOP_STREAM from $state: ${decision.effects}"
            )
        }
    }

    @Test
    fun aRecordingStopNeverStopsTheStream() {
        listOf(startingBoth, streamAndRecording).forEach { state ->
            listOf(Event.STOP_RECORDING, Event.RECORDING_ENDED).forEach { event ->
                val decision = CaptureLifetime.reduce(state, event)
                assertTrue(decision.state.stream, "$event from $state must keep the stream")
                assertTrue(Effect.STOP_PUBLISHER !in decision.effects && Effect.RELEASE_CAPTURE !in decision.effects, "$event from $state: ${decision.effects}")
            }
        }
    }

    @Test
    fun theRecordingIsAlwaysEndedBeforeTheCaptureIsReleased() {
        val ends = setOf(Effect.STOP_RECORDER, Effect.DETACH_RECORDER, Effect.END_RECORDING_CAPTURE_LOST, Effect.ABORT_RECORDING_START)
        val states = listOf(nothing, startingStream, startingRecording, startingBoth, streamOnly, recordingOnly, streamAndRecording)
        states.forEach { state ->
            Event.entries.forEach { event ->
                val effects = CaptureLifetime.reduce(state, event).effects
                val release = effects.indexOf(Effect.RELEASE_CAPTURE)
                val end = effects.indexOfFirst { it in ends }
                if (release >= 0 && end >= 0) assertTrue(end < release, "$event from $state: $effects")
            }
        }
    }

    // ---- stop-reason classification (spec "Classification of today's stopStream calls") ----

    @Test
    fun streamOnlyReasons_areStreamStops() {
        listOf(
            // Floating button, in-app button, tile, notification action, grabber preview Stop, remote stop, unpair,
            // mic toggle restart (all external: they also arrive as Intentable.StopStream, which never classifies)
            "OverlayService", "User action: Button", "TileActionService.onClick", "WebRtcModuleService. User action: Notification",
            "UsbGrabberPreview", "remote", "remote-revoked", "PairingViewModel.unpair", "OverlayServiceMicToggle",
            // Network and publisher errors, missing configuration, screen off, RecoverError
            "PublisherPermanent", "InternalError", "UsbGrabberWhipConfigMissing", "UsbGrabberPublisherFailed", "ScreenOff",
            "RecoverError"
        ).forEach { reason -> assertEquals(Event.STOP_STREAM, CaptureLifetime.stopEventFor(reason), reason) }
    }

    @Test
    fun captureLossReasons_endTheCapture() {
        listOf(
            "ProjectionCoordinator.onStop[g=3]", "CaptureFatal", "UsbGrabberLost", "Destroy", "HandleMessageException", null
        ).forEach { reason -> assertEquals(Event.CAPTURE_LOST, CaptureLifetime.stopEventFor(reason), "$reason") }
    }

    @Test
    fun failedCaptureStarts_endTheCapture() {
        listOf(
            "StartProjectionInterrupted", "StartProjectionFailed", "ProjectionAcquireRejected", "AudioStartBlocked",
            "UsbGrabberForegroundFailed", "UsbGrabberOpenFailed", "UsbGrabberCaptureFailed"
        ).forEach { reason -> assertEquals(Event.CAPTURE_LOST, CaptureLifetime.stopEventFor(reason), reason) }
    }

    @Test
    fun anUnknownReasonNeverEndsARecording() {
        listOf("whatever", "", "CaptureFatalX", "UsbGrabberLostX").forEach { reason ->
            assertEquals(Event.STOP_STREAM, CaptureLifetime.stopEventFor(reason), reason)
        }
    }
}
