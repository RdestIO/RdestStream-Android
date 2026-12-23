package info.dvkr.screenstream.recording

import android.view.Surface
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

public enum class RecordingError { NO_FOLDER, FOLDER_UNAVAILABLE, NO_SPACE, ENCODER, WRITE, CAPTURE_LOST, UNSUPPORTED }

/**
 * UNAVAILABLE = no permission, mic not allowed for this session, or AudioRecord failed (at start or mid-session): the
 * file's audio track is silence. MUTED: the microphone runs and zeros are written.
 */
public enum class RecordingAudio { ON, MUTED, UNAVAILABLE }

public sealed interface RecordingState {
    public data class Idle(val lastError: RecordingError? = null) : RecordingState
    public data object Starting : RecordingState

    /** [segmentIndex]: 0 for the session's first file, +1 for every file started after it (rotation or reopen). */
    public data class Recording(val startedAtElapsedRealtimeMs: Long, val segmentIndex: Int, val audio: RecordingAudio) : RecordingState

    /** The session has ended and its files are being finalized: as long as the storage takes, or until [RecordingController.abandonSaving]. */
    public data object Stopping : RecordingState
}

/**
 * A session is recording or finalizing its files: the streaming module's service hosting it stays in the foreground, so the process is
 * kept, until the last file is final.
 */
public val RecordingState.holdsForeground: Boolean
    get() = this is RecordingState.Recording || this is RecordingState.Stopping

public interface RecordingController {
    public val state: StateFlow<RecordingState>

    /** The save in progress while [RecordingState.Stopping]: an id no other save in this process has. Null in any other state. */
    public val savingId: StateFlow<Long?>

    /**
     * Each file renamed to its final name, announced once, including the file a stop or a session failure closes. A file
     * left as `.part` because the rename failed is not announced. No replay: a collector sees files finished after it
     * subscribed.
     */
    public val finishedFiles: SharedFlow<RecordingFile>

    /** Build.VERSION.SDK_INT >= 26. */
    public val isSupported: Boolean

    /** NO_FOLDER / FOLDER_UNAVAILABLE / NO_SPACE / UNSUPPORTED, or null when a recording could start now. Cheap; callable from the main thread. */
    public fun startBlocker(): RecordingError?

    /**
     * UI/overlay intent: mark Starting (the active streaming module then brings the capture up and calls beginSession).
     * Returns false and leaves the state untouched when the state is not Idle. Returns false and sets Idle(lastError)
     * when startBlocker() != null.
     */
    public fun markStarting(): Boolean

    /**
     * Called by a streaming module once its capture is up. Accepted only in Starting (see [markStarting]); in any other
     * state it returns null and changes nothing.
     *
     * micAllowed = the hosting foreground service has the microphone type AND RECORD_AUDIO is granted.
     *
     * onEnded is invoked exactly once, on an internal thread, when the session ends for a reason the module did not
     * request (ENCODER, WRITE, NO_SPACE, FOLDER_UNAVAILABLE), after the file is closed (or its saving abandoned) and the state
     * is Idle(error). Until then the state is Stopping.
     * It is never invoked for a [RecordingSession.stop] or when this returns null.
     *
     * Blocking (creates the first file); call it off the main thread. Returns null (and sets Idle(lastError)) when it
     * cannot start.
     */
    public fun beginSession(micAllowed: Boolean, micMuted: Boolean, onEnded: (RecordingError) -> Unit): RecordingSession?

    /** Clears Starting back to Idle(error) when the module could not bring the capture up. No-op in any other state. */
    public fun abortStarting(error: RecordingError?)

    /** Idle(lastError) -> Idle(null). No-op in any other state. */
    public fun clearLastError()

    /**
     * The user's end of the save [saveId] (see [savingId]) while it waits for storage: Idle at once, with the session's stop error, else
     * its failure, else WRITE. The writer is left to finish or stay blocked; a file it finalizes later is not announced in
     * [finishedFiles], and a failure teardown's onEnded runs now. No-op for any other save and in any other state.
     */
    public fun abandonSaving(saveId: Long)
}

/**
 * One recording. Calls on a session that has ended are no-ops (openVideo throws) and never touch a later session.
 * Methods wait for the codecs (openVideo also for creating its file), never for file writes, and are meant for the
 * streaming module's own thread, not the main thread.
 */
public interface RecordingSession {
    /**
     * Opens (or reopens after closeVideo) the video input. Returns the encoder's input Surface; the caller draws into it
     * and sets each frame's presentation time in nanoseconds on the SystemClock.elapsedRealtimeNanos timebase. A reopen
     * starts a new file. Size is the caller's capture size; the session reduces it itself if the codec cannot take it
     * and reports the size actually used. Calling it while the input is open closes the current input first.
     *
     * The caller stops drawing into the Surface and releases its own EGL surface before closeVideo/stop. When the
     * session ends on its own (onEnded), the Surface is already released: drawing into it fails until the caller drops it.
     *
     * @throws RecordingException when the session has ended, or when the encoder (ENCODER) or the next file
     * (FOLDER_UNAVAILABLE, NO_SPACE) cannot be opened. In the second case the session ends with that error and onEnded
     * is invoked as for any other failure.
     */
    public fun openVideo(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean): VideoInput

    /**
     * Hands the current file to the session's writer, which finalizes it after what is already queued; the session stays
     * alive for a reopen. Waits for the encoder, never for storage. A file that cannot be finalized ends the session with
     * WRITE through onEnded.
     */
    public fun closeVideo()

    /** muted => zeros are written, the track stays. */
    public fun setMicMuted(muted: Boolean)

    /**
     * Ends the session: stops the encoders and hands the last file to the writer. error = null for a user stop,
     * CAPTURE_LOST when the capture died. Waits for the encoders, never for storage. The state is Stopping until the
     * writer has finalized every file, then Idle(error), or, when error is null, Idle with the writer's error (WRITE when
     * a file could not be finalized). Idempotent; a later call returns at once.
     */
    public fun stop(error: RecordingError?)
}

public class VideoInput(public val surface: Surface, public val width: Int, public val height: Int, public val fps: Int)

/** [error]: why the session ended; null when it had already been stopped by the module without an error. */
public class RecordingException(public val error: RecordingError?, message: String, cause: Throwable? = null) :
    Exception(message, cause)
