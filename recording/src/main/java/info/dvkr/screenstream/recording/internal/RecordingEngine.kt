package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.recording.VideoInput

/** What a running engine reports, from its own threads. */
internal interface EngineEvents {
    fun onSegmentStarted(index: Int)
    fun onAudioChanged(audio: RecordingAudio)

    /** A file got its final name. From the writer thread; can arrive after the session has ended. Must not block. */
    fun onFileFinished(file: RecordingFile)

    /** The recording cannot go on. Must not block: the controller finishes the engine on its own thread. */
    fun onFailed(error: RecordingError)
}

/** One session's encoders, audio capture and files. */
internal interface RecordingEngine {
    val audio: RecordingAudio

    /** @throws info.dvkr.screenstream.recording.RecordingException after reporting the error through [EngineEvents.onFailed]. */
    fun openVideo(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean): VideoInput

    /**
     * Stops the encoder and hands its files to the writer; never waits for storage. A file that cannot be finalized reports WRITE
     * through [EngineEvents.onFailed].
     */
    fun closeVideo()
    fun setMicMuted(muted: Boolean)

    /**
     * Stops the encoders and the audio capture, hands every open file to the writer and returns; never waits for storage. [onFinalized]
     * runs once, from the writer thread, when every file is final: null, or the error that ended a file. Called once.
     */
    fun finish(onFinalized: (RecordingError?) -> Unit)
}

internal interface RecordingBackend {
    val isSupported: Boolean

    /** Folder and free space; only called when [isSupported]. */
    fun startBlocker(): RecordingError?

    /** Creates the first file and starts the audio capture. @throws RecordingFailure */
    fun open(micAllowed: Boolean, micMuted: Boolean, events: EngineEvents): RecordingEngine

    /** The error a start that failed in [open] ends with. Blocking; off the main thread. */
    fun refineStartError(error: RecordingError, cause: Throwable?): RecordingError = error

    /** Keeps the CPU awake while an engine's files are finalized, until closed. */
    fun keepAwake(): AutoCloseable = AutoCloseable {}
}
