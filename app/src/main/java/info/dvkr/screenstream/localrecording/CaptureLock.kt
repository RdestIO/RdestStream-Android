package info.dvkr.screenstream.localrecording

import androidx.annotation.StringRes
import info.dvkr.screenstream.R
import info.dvkr.screenstream.recording.RecordingState

/**
 * What holds the capture (MediaProjection or USB grabber) right now: a stream, a local recording, or both. While it
 * is held, the video source must not change and the app must not be replaced by an update install, which kills the
 * process and leaves a recording's open file unfinished.
 */
internal enum class CaptureLock {
    STREAM, RECORDING, STREAM_AND_RECORDING;

    internal companion object {
        /**
         * @param streaming the module's network side is up (StreamingModule.isStreaming).
         * @param capturing the module's capture is up, for a stream or a recording (StreamingModule.isCapturing).
         * @param recording counts from Starting (the capture may not be up yet) to the end of Stopping (the file is
         *   still being closed).
         */
        internal fun of(streaming: Boolean, capturing: Boolean, recording: RecordingState): CaptureLock? {
            val recordingActive = recording !is RecordingState.Idle || (capturing && streaming.not())
            return when {
                streaming && recordingActive -> STREAM_AND_RECORDING
                streaming -> STREAM
                recordingActive -> RECORDING
                else -> null
            }
        }
    }
}

@StringRes
internal fun CaptureLock.videoSourceLockedRes(): Int = when (this) {
    CaptureLock.STREAM -> R.string.app_video_source_locked
    CaptureLock.RECORDING -> R.string.app_video_source_locked_recording
    CaptureLock.STREAM_AND_RECORDING -> R.string.app_video_source_locked_stream_and_recording
}

@StringRes
internal fun CaptureLock.updateBlockedRes(): Int = when (this) {
    CaptureLock.STREAM -> R.string.app_update_streaming
    CaptureLock.RECORDING -> R.string.app_update_recording
    CaptureLock.STREAM_AND_RECORDING -> R.string.app_update_stream_and_recording
}
