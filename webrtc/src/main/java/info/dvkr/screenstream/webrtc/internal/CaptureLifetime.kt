package info.dvkr.screenstream.webrtc.internal

/**
 * Who keeps the capture (MediaProjection + VirtualDisplay, or the USB grabber) alive: the stream, a local recording,
 * or both.
 *
 * Pure. [WebRtcStreamingService] derives [State] from its own fields on every event and executes the [Effect]s in
 * list order; [Decision.state] is the state those effects leave behind.
 */
internal object CaptureLifetime {

    internal enum class Capture { NONE, STARTING, UP }

    /** [stream]: the network side runs (UP) or is part of the pending start (STARTING). Same for [recording]. */
    internal data class State(val capture: Capture = Capture.NONE, val stream: Boolean = false, val recording: Boolean = false)

    internal enum class Event {
        START_STREAM,
        START_RECORDING,

        /** The capture a STARTING state waited for is up. */
        CAPTURE_UP,

        /** The network side only: every stop the spec files under "Stream only". */
        STOP_STREAM,

        /** The recording is stopped: by the user, or by a failure on the module's side (its drawing). */
        STOP_RECORDING,

        /** The recording session ended on its own (RecordingController onEnded), or it could not be attached. */
        RECORDING_ENDED,

        /** The capture is gone or never came up: "Capture loss", and every failed capture start. */
        CAPTURE_LOST
    }

    internal enum class Effect {
        /** Consent or grabber, foreground service; for a stream also the first publisher attempt, as in 1.8.0. */
        START_CAPTURE,

        /** The pending capture start is also for the recording: it attaches once the capture is up. */
        RECORD_WHEN_CAPTURED,

        /** The stream joins the running capture: no consent, no second VirtualDisplay. */
        START_PUBLISHER,

        /** Publisher, WHIP and reconnect state only. */
        STOP_PUBLISHER,

        /** Begins a session, puts the screen capture at full size, opens the recorder's video input. */
        ATTACH_RECORDER,

        /** Stop drawing, finalize the file (user stop, or a module-side failure). */
        STOP_RECORDER,

        /** The session already ended: stop drawing into its released Surface. */
        DETACH_RECORDER,

        /** Stop drawing, finalize the file with CAPTURE_LOST. */
        END_RECORDING_CAPTURE_LOST,

        /** RecordingController.abortStarting: the capture the recording waited for will not come up for it. */
        ABORT_RECORDING_START,

        /** The screen capture goes back to the stream size of 1.8.0. */
        CAPTURE_STREAM_SIZE,

        /** Projection or grabber, ProjectionCoordinator, foreground service, session locks. */
        RELEASE_CAPTURE
    }

    internal data class Decision(val state: State, val effects: List<Effect>)

    internal fun reduce(state: State, event: Event): Decision = when (state.capture) {
        Capture.NONE -> fromNone(state, event)
        Capture.STARTING -> fromStarting(state, event)
        Capture.UP -> fromUp(state, event)
    }

    private fun fromNone(state: State, event: Event): Decision = when (event) {
        Event.START_STREAM -> Decision(State(Capture.STARTING, stream = true), listOf(Effect.START_CAPTURE))
        Event.START_RECORDING -> Decision(State(Capture.STARTING, recording = true), listOf(Effect.START_CAPTURE))
        // Idempotent full teardown, as stopStream did in 1.8.0 with nothing running.
        Event.STOP_STREAM, Event.CAPTURE_LOST -> Decision(State(), listOf(Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE))
        Event.CAPTURE_UP, Event.STOP_RECORDING, Event.RECORDING_ENDED -> Decision(state, emptyList())
    }

    private fun fromStarting(state: State, event: Event): Decision = when (event) {
        // A start is pending: a second stream start is ignored, as in 1.8.0.
        Event.START_STREAM -> Decision(state, emptyList())

        Event.START_RECORDING ->
            if (state.recording) Decision(state, emptyList())
            else Decision(state.copy(recording = true), listOf(Effect.RECORD_WHEN_CAPTURED))

        Event.CAPTURE_UP ->
            Decision(state.copy(capture = Capture.UP), if (state.recording) listOf(Effect.ATTACH_RECORDER) else emptyList())

        Event.STOP_STREAM ->
            if (state.recording) Decision(state.copy(stream = false), listOf(Effect.STOP_PUBLISHER))
            else Decision(State(), listOf(Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE))

        Event.STOP_RECORDING -> when {
            state.recording.not() -> Decision(state, emptyList())
            state.stream -> Decision(state.copy(recording = false), listOf(Effect.ABORT_RECORDING_START))
            else -> Decision(State(), listOf(Effect.ABORT_RECORDING_START, Effect.RELEASE_CAPTURE))
        }

        Event.RECORDING_ENDED -> Decision(state, emptyList())

        Event.CAPTURE_LOST -> Decision(
            State(),
            buildList {
                if (state.recording) add(Effect.ABORT_RECORDING_START)
                add(Effect.STOP_PUBLISHER)
                add(Effect.RELEASE_CAPTURE)
            }
        )
    }

    private fun fromUp(state: State, event: Event): Decision = when (event) {
        Event.START_STREAM ->
            if (state.stream) Decision(state, emptyList())
            else Decision(state.copy(stream = true), listOf(Effect.START_PUBLISHER))

        // RecordingController.markStarting() accepts a start only in Idle, so a recording still attached here has
        // already ended on its own (its onEnded is still queued): a new session replaces it.
        Event.START_RECORDING ->
            if (state.recording) Decision(state, listOf(Effect.DETACH_RECORDER, Effect.ATTACH_RECORDER))
            else Decision(state.copy(recording = true), listOf(Effect.ATTACH_RECORDER))

        Event.CAPTURE_UP -> Decision(state, emptyList())

        Event.STOP_STREAM ->
            if (state.recording) Decision(state.copy(stream = false), listOf(Effect.STOP_PUBLISHER))
            else Decision(State(), listOf(Effect.STOP_PUBLISHER, Effect.RELEASE_CAPTURE))

        Event.STOP_RECORDING -> recorderGone(state, Effect.STOP_RECORDER)
        Event.RECORDING_ENDED -> recorderGone(state, Effect.DETACH_RECORDER)

        Event.CAPTURE_LOST -> Decision(
            State(),
            buildList {
                if (state.recording) add(Effect.END_RECORDING_CAPTURE_LOST)
                add(Effect.STOP_PUBLISHER)
                add(Effect.RELEASE_CAPTURE)
            }
        )
    }

    private fun recorderGone(state: State, end: Effect): Decision = when {
        state.recording.not() -> Decision(state, emptyList())
        state.stream -> Decision(state.copy(recording = false), listOf(end, Effect.CAPTURE_STREAM_SIZE))
        else -> Decision(State(), listOf(end, Effect.RELEASE_CAPTURE))
    }

    private val CAPTURE_LOST_REASONS: Set<String> = setOf(
        // Capture loss
        "CaptureFatal", "UsbGrabberLost", "Destroy", "HandleMessageException",
        // A capture start that failed: there is no capture to keep
        "StartProjectionInterrupted", "StartProjectionFailed", "ProjectionAcquireRejected", "AudioStartBlocked",
        "UsbGrabberForegroundFailed", "UsbGrabberOpenFailed", "UsbGrabberCaptureFailed"
    )

    /**
     * The lifetime event for one of this module's own stop reasons. Anything not known to end the capture is a stream
     * stop, so a new stop site can never end a recording by omission. External requests
     * (`Intentable.StopStream`) are always [Event.STOP_STREAM] and do not come through here.
     */
    internal fun stopEventFor(reason: String?): Event = when {
        reason == null -> Event.CAPTURE_LOST
        reason in CAPTURE_LOST_REASONS -> Event.CAPTURE_LOST
        reason.startsWith("ProjectionCoordinator.onStop") -> Event.CAPTURE_LOST
        else -> Event.STOP_STREAM
    }
}
