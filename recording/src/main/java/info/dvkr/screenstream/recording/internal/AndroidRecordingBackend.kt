package info.dvkr.screenstream.recording.internal

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingFolder

internal class AndroidRecordingBackend(
    context: Context,
    private val appSettings: AppSettings,
    sdkInt: Int = Build.VERSION.SDK_INT,
) : RecordingBackend {

    private companion object {
        private const val WAKE_LOCK_TAG = "RdestStream:recordingFinalize"

        // A cap on the CPU lock alone, for a writer that never returns; the recording's state does not depend on it.
        private const val WAKE_LOCK_CAP_MS = 10 * 60 * 1_000L
    }

    private val context: Context = context.applicationContext

    override val isSupported: Boolean = sdkInt >= Build.VERSION_CODES.O

    override fun startBlocker(): RecordingError? {
        val treeUri = folderUri() ?: return RecordingError.NO_FOLDER
        var free: Long? = null
        // One open of the root answers both: the folder is there, and the free space on its volume.
        when (RecordingFolder.access(context, treeUri) { root -> free = rootAvailableBytes(root) }) {
            FolderAccess.MISSING, FolderAccess.GRANT_LOST -> return RecordingError.FOLDER_UNAVAILABLE
            FolderAccess.REACHABLE, FolderAccess.UNKNOWN -> Unit
        }
        val bytes = free ?: return null
        return if (FreeSpace.isEnough(bytes)) null else RecordingError.NO_SPACE
    }

    override fun refineStartError(error: RecordingError, cause: Throwable?): RecordingError =
        FolderFailure.reason(error, cause) { folderUri()?.let { RecordingFolder.access(context, it) } ?: FolderAccess.UNKNOWN }

    override fun open(micAllowed: Boolean, micMuted: Boolean, events: EngineEvents): RecordingEngine {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) throw RecordingFailure(RecordingError.UNSUPPORTED, "API ${Build.VERSION.SDK_INT}")
        val treeUri = folderUri() ?: throw RecordingFailure(RecordingError.NO_FOLDER, "No recording folder")
        val factory = SafSegmentFactory(context, treeUri, onFinished = events::onFileFinished)
        val first = factory.create()
        return try {
            RecordingEngineImpl(factory, first, micAllowed, micMuted, events, AndroidEngineParts(context))
        } catch (cause: Throwable) {
            runCatching { first.discard() }
            throw cause
        }
    }

    override fun keepAwake(): AutoCloseable {
        val lock = runCatching {
            context.getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_CAP_MS)
            }
        }.onFailure { XLog.w(getLog("keepAwake", "Wake lock failed: ${it.message}"), it) }.getOrNull()
        return AutoCloseable { runCatching { if (lock?.isHeld == true) lock.release() } }
    }

    private fun folderUri(): Uri? = appSettings.data.value.recordingFolderUri.takeIf { it.isNotBlank() }?.toUri()

    // A read-only descriptor of the tree's root directory; throws what the open throws. Without a descriptor, or with one that is not a
    // directory's, the space is unknown here and the first file's descriptor decides in open().
    private fun rootAvailableBytes(root: Uri): Long? = context.contentResolver.openFileDescriptor(root, "r")?.use { descriptor ->
        try {
            if (OsConstants.S_ISDIR(Os.fstat(descriptor.fileDescriptor).st_mode).not()) null
            else Os.fstatvfs(descriptor.fileDescriptor).let { FreeSpace.availableBytes(it.f_bavail, it.f_frsize) }
        } catch (cause: Exception) {
            XLog.d(getLog("rootAvailableBytes", "Unknown: ${cause.message}"))
            null
        }
    }
}
