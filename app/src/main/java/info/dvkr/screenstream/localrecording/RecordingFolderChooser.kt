package info.dvkr.screenstream.localrecording

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.recording.RecordingFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal object RecordingFolderChooser {

    private const val GRANT_FLAGS: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    /**
     * Takes the persisted grant on a tree picked with ACTION_OPEN_DOCUMENT_TREE, probes it, stores it only when the
     * probe passes, and gives back the grant no longer needed ([RecordingFolderGrants.toRelease]). Runs to the end
     * even when the caller is cancelled: stopping between the take and the store would leave a stray grant.
     */
    internal suspend fun choose(context: Context, appSettings: AppSettings, treeUri: Uri): RecordingFolder.Probe =
        withContext(NonCancellable + Dispatchers.IO) {
            val resolver = context.contentResolver
            val previous = appSettings.data.value.recordingFolderUri
            val chosen = treeUri.toString()

            val taken = runCatching { resolver.takePersistableUriPermission(treeUri, GRANT_FLAGS) }
                .onFailure { XLog.w(getLog("choose", "takePersistableUriPermission: ${it.message}"), it) }
                .isSuccess
            val probe = if (taken) {
                runCatching { RecordingFolder.probe(context, treeUri) }
                    .onFailure { XLog.w(getLog("choose", "probe: ${it.message}"), it) }
                    .getOrDefault(RecordingFolder.Probe.NotWritable)
            } else {
                RecordingFolder.Probe.PermissionMissing
            }
            val accepted = probe == RecordingFolder.Probe.Ok
            XLog.i(getLog("choose", "probe=$probe"))

            if (accepted) appSettings.updateData { copy(recordingFolderUri = chosen) }
            RecordingFolderGrants.toRelease(previous = previous, chosen = chosen, accepted = accepted)
                ?.let { release(resolver, it.toUri()) }
            probe
        }

    /** The chosen folder's name while its grant persists. Blocking: asks the provider. */
    internal fun label(context: Context, folderUri: String): RecordingFolderLabel {
        if (folderUri.isBlank()) return RecordingFolderLabel.NotChosen
        val treeUri = folderUri.toUri()
        return runCatching {
            // A grant lost to a removed SD card or a backup restored on another device: as good as no folder.
            if (RecordingFolder.hasPersistedPermission(context, treeUri).not()) return@runCatching RecordingFolderLabel.NotChosen
            val name = RecordingFolder.displayName(context, treeUri)
            RecordingFolderLabel.Chosen(name ?: DocumentsContract.getTreeDocumentId(treeUri), found = name != null)
        }.getOrElse { cause ->
            XLog.w(getLog("label", "${cause.message}"), cause)
            RecordingFolderLabel.NotChosen
        }
    }

    private fun release(resolver: ContentResolver, treeUri: Uri) {
        runCatching { resolver.releasePersistableUriPermission(treeUri, GRANT_FLAGS) }
            .onSuccess { XLog.i(getLog("release", "Released a folder grant")) }
            .onFailure { XLog.w(getLog("release", "${it.message}"), it) }
    }
}

internal sealed interface RecordingFolderLabel {
    /** Not read yet. */
    data object Unknown : RecordingFolderLabel
    data object NotChosen : RecordingFolderLabel

    /** [found]: the provider gave the folder's name; otherwise [name] is the folder's id. */
    data class Chosen(val name: String, val found: Boolean) : RecordingFolderLabel
}
