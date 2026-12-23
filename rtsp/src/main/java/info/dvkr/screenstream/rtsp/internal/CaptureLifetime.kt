package info.dvkr.screenstream.rtsp.internal

import info.dvkr.screenstream.recording.RecordingError

/** What keeps the capture (MediaProjection + VirtualDisplay, or the USB grabber) up. */
internal data class CaptureHolders(val stream: Boolean, val recording: Boolean) {
    val any: Boolean get() = stream || recording

    companion object {
        val NONE: CaptureHolders = CaptureHolders(stream = false, recording = false)
    }
}

/** What a stop ends. */
internal enum class StopScope {
    /** The network side and the stream's encoders. A recording keeps the capture. */
    STREAM,

    /** The capture itself, and with it the stream and the recording (the file is closed as CAPTURE_LOST). */
    CAPTURE
}

/** How the capture changes size while it runs. */
internal enum class CaptureResizePath {
    /** VirtualDisplay detached, resized and handed a surface on a fresh SurfaceTexture: the module's rotation path. */
    SWAP_SURFACE,

    /** VirtualDisplay released and created again on the resized SurfaceTexture: the one path measured correct (API < 34). */
    RECREATE
}

/**
 * The capture lives while a stream or a recording needs it. Pure: the decisions of RtspStreamingService, kept apart so
 * every row of the design's lifetime table and every stop reason has a JVM test.
 */
internal object CaptureLifetime {

    internal sealed interface Event {
        data object StartStream : Event
        data object StartRecording : Event

        /** stopStream: [scope] from [scopeOf], or STREAM for a stop that came in as RtspEvent.Intentable.StopStream. */
        data class Stop(val scope: StopScope) : Event

        /** The user (or the app) stops the recording. */
        data object StopRecording : Event

        /** The recording ended on its own (RecordingSession onEnded, or its renderer output failed). */
        data object RecordingEnded : Event
    }

    internal data class Decision(
        /** Bring the capture up first: consent or grabber, foreground service. */
        val startCapture: Boolean = false,
        val attachStream: Boolean = false,
        val attachRecorder: Boolean = false,
        val detachStream: Boolean = false,
        val detachRecorder: Boolean = false,
        /** The error the recording is stopped with when [detachRecorder]; null for a stop the user asked for. */
        val recordingError: RecordingError? = null,
        /** Nothing needs the capture any more: release it, the projection and the foreground service. */
        val releaseCapture: Boolean = false,
    ) {
        companion object {
            val NOTHING: Decision = Decision()
        }
    }

    fun decide(holders: CaptureHolders, event: Event): Decision = when (event) {
        Event.StartStream -> when {
            holders.stream -> Decision.NOTHING
            holders.recording -> Decision(attachStream = true)
            else -> Decision(startCapture = true, attachStream = true)
        }

        Event.StartRecording -> when {
            holders.recording -> Decision.NOTHING
            holders.stream -> Decision(attachRecorder = true)
            else -> Decision(startCapture = true, attachRecorder = true)
        }

        is Event.Stop -> when (event.scope) {
            StopScope.STREAM -> when {
                holders.recording -> Decision(detachStream = holders.stream)
                // Without a recording, as before: the whole session goes, also when nothing was running.
                else -> Decision(detachStream = holders.stream, releaseCapture = true)
            }

            StopScope.CAPTURE -> Decision(
                detachStream = holders.stream,
                detachRecorder = holders.recording,
                recordingError = if (holders.recording) RecordingError.CAPTURE_LOST else null,
                releaseCapture = true
            )
        }

        Event.StopRecording -> when {
            !holders.recording -> Decision.NOTHING
            holders.stream -> Decision(detachRecorder = true)
            else -> Decision(detachRecorder = true, releaseCapture = true)
        }

        Event.RecordingEnded -> when {
            !holders.recording -> Decision.NOTHING
            holders.stream -> Decision(detachRecorder = true)
            else -> Decision(detachRecorder = true, releaseCapture = true)
        }
    }

    // The stops that end the capture itself. Every other reason - each one the app passes to stopStream, and the
    // module's own network, configuration and stream-encoder failures - ends the stream only.
    private val CAPTURE_REASONS: Set<String> = setOf(
        "Destroy",                // the module is stopped or replaced
        "HandleMessageException", // the module's event loop failed: nothing it holds can be trusted
        "UsbGrabberLost",         // the grabber is gone
        "CaptureFatal"            // the renderer's input side or the capture's resize failed
    )
    private const val PROJECTION_STOPPED_PREFIX = "ProjectionCoordinator.onStop"

    /** The scope of a stop the module raises itself. */
    fun scopeOf(reason: String?): StopScope = when {
        reason == null -> StopScope.STREAM
        reason in CAPTURE_REASONS -> StopScope.CAPTURE
        reason.startsWith(PROJECTION_STOPPED_PREFIX) -> StopScope.CAPTURE
        else -> StopScope.STREAM
    }

    /** The capture's size: the stream's own while it is alone, the full source while a recording needs it. */
    fun captureSize(recording: Boolean, streamSize: Pair<Int, Int>?, sourceSize: Pair<Int, Int>): Pair<Int, Int> =
        if (recording || streamSize == null) sourceSize else streamSize

    /**
     * How to resize a running screen capture. [streamOnly]: no recording before or after the change (a rotation of a
     * stream alone), which keeps the module's existing path. Anything a recording takes part in re-creates the
     * VirtualDisplay where that is allowed; API 34+ allows one VirtualDisplay per projection, so it swaps the surface.
     */
    fun resizePath(sdkInt: Int, streamOnly: Boolean): CaptureResizePath =
        if (streamOnly || sdkInt >= 34) CaptureResizePath.SWAP_SURFACE else CaptureResizePath.RECREATE

    /**
     * The recording may use the microphone: RECORD_AUDIO is granted and the foreground service holds the microphone
     * type (from API 30 a service without it records silence; before that no type is needed).
     */
    fun recordingMicAllowed(recordAudioGranted: Boolean, sdkInt: Int, foregroundServiceHasMicrophone: Boolean): Boolean =
        recordAudioGranted && (sdkInt < 30 || foregroundServiceHasMicrophone)

    /** Silence in the recording unless the module's microphone is on (StreamingModule.MicState.ON). */
    fun recordingMicMuted(enableMic: Boolean, muteMic: Boolean): Boolean = !enableMic || muteMic

    /**
     * The recording's frame rate: 30 for the screen; for the grabber the rate it reports, but no more than 30. The
     * renderer draws on its own clock at this rate, and a grabber's reported rate is the mode's nominal one: the
     * tested 18ec:9186 reports 60 at 800x600 and delivers about 38, so at 60 the file was mostly repeated frames.
     */
    fun recordingFps(grabberFps: Int?): Int = grabberFps?.takeIf { it > 0 }?.coerceAtMost(MAX_RECORDING_FPS) ?: MAX_RECORDING_FPS

    private const val MAX_RECORDING_FPS: Int = 30
}
