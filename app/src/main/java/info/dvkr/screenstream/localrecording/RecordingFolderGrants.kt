package info.dvkr.screenstream.localrecording

import androidx.annotation.StringRes
import info.dvkr.screenstream.R
import info.dvkr.screenstream.recording.RecordingFolder

internal object RecordingFolderGrants {

    /**
     * The tree URI whose persisted grant to give back after a pick, or null. Accepted: the replaced folder's.
     * Rejected: the one just taken for the probe. Picking the current folder again gives back nothing, whatever
     * the probe says: the grant it would release is the one the setting still points at.
     */
    internal fun toRelease(previous: String, chosen: String, accepted: Boolean): String? = when {
        chosen == previous -> null
        accepted -> previous.takeIf { it.isNotBlank() }
        else -> chosen
    }
}

/** Why a picked folder was refused, or null for one that was accepted. */
@StringRes
internal fun RecordingFolder.Probe.rejectionRes(): Int? = when (this) {
    RecordingFolder.Probe.Ok -> null
    RecordingFolder.Probe.NotWritable, RecordingFolder.Probe.PermissionMissing -> R.string.app_recording_folder_not_writable
    RecordingFolder.Probe.NotSeekable -> R.string.app_recording_folder_not_suitable
}
