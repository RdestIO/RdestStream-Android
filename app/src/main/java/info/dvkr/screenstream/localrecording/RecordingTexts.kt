package info.dvkr.screenstream.localrecording

import androidx.annotation.StringRes
import info.dvkr.screenstream.R
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingFolder
import info.dvkr.screenstream.recording.RecordingState
import java.util.Locale

@StringRes
internal fun RecordingError.messageRes(): Int = when (this) {
    RecordingError.NO_FOLDER -> R.string.app_recording_error_no_folder
    RecordingError.FOLDER_UNAVAILABLE -> R.string.app_recording_error_folder_unavailable
    RecordingError.NO_SPACE -> R.string.app_recording_error_no_space
    RecordingError.ENCODER -> R.string.app_recording_error_encoder
    RecordingError.WRITE -> R.string.app_recording_error_write
    RecordingError.CAPTURE_LOST -> R.string.app_recording_error_capture_lost
    // Below API 26 the card and the bubble are not shown, so this is never seen there.
    RecordingError.UNSUPPORTED -> R.string.app_recording_error_unsupported
}

internal fun RecordingError.offersFolderChoice(): Boolean = this == RecordingError.NO_FOLDER || this == RecordingError.FOLDER_UNAVAILABLE

/** The card's error row offers the picker, except while no folder is chosen: the card's main action is the picker then. */
internal fun RecordingError.offersFolderChoiceBeside(label: RecordingFolderLabel): Boolean =
    offersFolderChoice() && label !is RecordingFolderLabel.NotChosen

/** The folder error the folder setting names instead of the folder, until the provider finds the folder again. */
internal fun folderSettingError(state: RecordingState, label: RecordingFolderLabel): RecordingError? =
    (state as? RecordingState.Idle)?.lastError?.takeIf { it.offersFolderChoice() && (label as? RecordingFolderLabel.Chosen)?.found != true }

internal fun folderPickClearsError(state: RecordingState, probe: RecordingFolder.Probe): Boolean =
    probe == RecordingFolder.Probe.Ok && state is RecordingState.Idle && state.lastError?.offersFolderChoice() == true

/** "m:ss" under an hour, "h:mm:ss" from there on. A negative span (clock read before the start) reads as zero. */
internal fun formatRecordingElapsed(elapsedMs: Long): String {
    val totalSeconds = elapsedMs.coerceAtLeast(0L) / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = totalSeconds % 3_600L / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    else String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
}
