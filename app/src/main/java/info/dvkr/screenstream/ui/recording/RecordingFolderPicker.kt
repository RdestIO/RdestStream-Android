package info.dvkr.screenstream.ui.recording

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.localrecording.RecordingFolderChooser
import info.dvkr.screenstream.localrecording.RecordingFolderLabel
import info.dvkr.screenstream.localrecording.folderPickClearsError
import info.dvkr.screenstream.localrecording.rejectionRes
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/** The recording folder's label, re-read on every resume: the grant can be lost while the app is away. */
@Composable
internal fun rememberRecordingFolderLabel(folderUri: String): State<RecordingFolderLabel> {
    val context = LocalContext.current
    val resumes = remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes.intValue += 1 }
    val initial = if (folderUri.isBlank()) RecordingFolderLabel.NotChosen else RecordingFolderLabel.Unknown
    return produceState(initialValue = initial, folderUri, resumes.intValue) {
        value = withContext(Dispatchers.IO) { RecordingFolderChooser.label(context.applicationContext, folderUri) }
    }
}

/**
 * [choose], then the folder error a good pick fixes goes. Both run to the end even when the caller is cancelled: [choose] stores the
 * folder all the same.
 */
internal suspend fun chooseClearingError(recordingController: RecordingController, choose: suspend () -> RecordingFolder.Probe): RecordingFolder.Probe =
    withContext(NonCancellable) {
        choose().also { probe -> if (folderPickClearsError(recordingController.state.value, probe)) recordingController.clearLastError() }
    }

@Stable
internal class RecordingFolderPicker internal constructor(
    private val launcher: ManagedActivityResultLauncher<Uri?, Uri?>,
    private val appSettings: AppSettings,
    private val message: MutableState<Int?>
) {
    internal fun launch() {
        // The picker opens where the current folder is; EXTRA_INITIAL_URI wants a document URI, not the bare tree.
        val current = appSettings.data.value.recordingFolderUri.takeIf { it.isNotBlank() }?.let { folder ->
            runCatching { folder.toUri().let { DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it)) } }
                .getOrNull()
        }
        runCatching { launcher.launch(current) }.onFailure { cause ->
            XLog.w(getLog("launch", "No folder picker: ${cause.message}"), cause)
            message.value = R.string.app_recording_folder_no_picker
        }
    }
}

/**
 * ACTION_OPEN_DOCUMENT_TREE plus [RecordingFolderChooser.choose]; a refused folder is named in a dialog, an accepted one
 * clears a folder error the last start left.
 */
@Composable
internal fun rememberRecordingFolderPicker(
    appSettings: AppSettings = koinInject(),
    recordingController: RecordingController = koinInject()
): RecordingFolderPicker {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val message = rememberSaveable { mutableStateOf<Int?>(null) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val probe = chooseClearingError(recordingController) { RecordingFolderChooser.choose(context.applicationContext, appSettings, treeUri) }
            message.value = probe.rejectionRes()
        }
    }

    message.value?.let { messageRes ->
        AlertDialog(
            onDismissRequest = { message.value = null },
            confirmButton = {
                TextButton(onClick = { message.value = null }) {
                    Text(text = stringResource(id = android.R.string.ok))
                }
            },
            text = { Text(text = stringResource(id = messageRes)) },
            shape = MaterialTheme.shapes.large
        )
    }

    return remember(launcher, appSettings) { RecordingFolderPicker(launcher, appSettings, message) }
}
