package info.dvkr.screenstream.ui.tabs.stream

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.module.StreamingModule
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.localrecording.AbandonSavingDialog
import info.dvkr.screenstream.localrecording.RecordBubbleSound
import info.dvkr.screenstream.localrecording.RecordingCardButton
import info.dvkr.screenstream.localrecording.RecordingFolderLabel
import info.dvkr.screenstream.localrecording.formatRecordingElapsed
import info.dvkr.screenstream.localrecording.messageRes
import info.dvkr.screenstream.localrecording.offersFolderChoiceBeside
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingState
import info.dvkr.screenstream.ui.recording.rememberRecordingFolderLabel
import info.dvkr.screenstream.ui.recording.rememberRecordingFolderPicker
import info.dvkr.screenstream.ui.recordings.RecordingsScreenRequest
import kotlinx.coroutines.delay
import org.koin.compose.koinInject

/** The recording card, for an active module that can feed a recording on a device that can record. */
@Composable
internal fun RecordingCardIfSupported(
    streamingModulesManager: StreamingModuleManager,
    modifier: Modifier = Modifier,
    recordingController: RecordingController = koinInject()
) {
    if (recordingController.isSupported.not()) return
    val module = streamingModulesManager.activeModuleStateFlow.collectAsStateWithLifecycle().value ?: return
    if (module.supportsRecording.not()) return
    RecordingCard(module = module, recordingController = recordingController, modifier = modifier)
}

@Composable
private fun RecordingCard(
    module: StreamingModule,
    recordingController: RecordingController,
    modifier: Modifier = Modifier,
    appSettings: AppSettings = koinInject(),
    recordingsRequest: RecordingsScreenRequest = koinInject()
) {
    val state = recordingController.state.collectAsStateWithLifecycle().value
    val savingId = recordingController.savingId.collectAsStateWithLifecycle().value
    val folderUri = appSettings.data.collectAsStateWithLifecycle().value.recordingFolderUri
    val folderLabel = rememberRecordingFolderLabel(folderUri).value
    val folderPicker = rememberRecordingFolderPicker(appSettings)
    var abandonDialog by remember { mutableStateOf(AbandonSavingDialog()) }
    LaunchedEffect(savingId) { abandonDialog = abandonDialog.onSavingId(savingId) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { abandonDialog = abandonDialog.onLeftForeground() }

    if (abandonDialog.shown(savingId)) {
        AlertDialog(
            onDismissRequest = { abandonDialog = abandonDialog.onWait() },
            confirmButton = {
                TextButton(onClick = { abandonDialog = abandonDialog.onConfirm(savingId, recordingController::abandonSaving) }) {
                    Text(text = stringResource(id = R.string.app_recording_abandon_saving_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { abandonDialog = abandonDialog.onWait() }) {
                    Text(text = stringResource(id = R.string.app_recording_abandon_saving_wait))
                }
            },
            title = { Text(text = stringResource(id = R.string.app_recording_abandon_saving_title)) },
            text = { Text(text = stringResource(id = R.string.app_recording_abandon_saving_text)) }
        )
    }

    ElevatedCard(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1F)
                    .padding(vertical = 4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = stringResource(id = R.string.app_recording_title), style = MaterialTheme.typography.titleMedium)
                    if (state is RecordingState.Recording) {
                        RecordingElapsed(
                            startedAtElapsedRealtimeMs = state.startedAtElapsedRealtimeMs,
                            modifier = Modifier.padding(start = 12.dp)
                        )
                    }
                }
                if (folderLabel is RecordingFolderLabel.Chosen) {
                    Text(
                        text = stringResource(id = R.string.app_recording_folder, folderLabel.name),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (RecordBubbleSound.silent(state)) {
                    Text(
                        text = stringResource(id = R.string.app_recording_no_sound),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            when (RecordingCardButton.of(state, folderNotChosen = folderLabel is RecordingFolderLabel.NotChosen)) {
                RecordingCardButton.CHOOSE_FOLDER ->
                    TextButton(onClick = folderPicker::launch) {
                        Text(text = stringResource(id = R.string.app_recording_choose_folder), maxLines = 1)
                    }

                RecordingCardButton.START ->
                    TextButton(onClick = { module.startRecording("StreamTab") }, enabled = folderLabel is RecordingFolderLabel.Chosen) {
                        Text(text = stringResource(id = R.string.app_recording_start), maxLines = 1)
                    }

                RecordingCardButton.STOP ->
                    TextButton(onClick = { module.stopRecording("StreamTab") }) {
                        Text(text = stringResource(id = R.string.app_recording_stop), maxLines = 1)
                    }

                RecordingCardButton.ABANDON_SAVING ->
                    TextButton(onClick = { abandonDialog = abandonDialog.onButton(savingId) }) {
                        Text(text = stringResource(id = R.string.app_recording_abandon_saving), maxLines = 1)
                    }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 8.dp),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = recordingsRequest::open) {
                Text(text = stringResource(id = R.string.app_recordings_title), maxLines = 1)
            }
        }

        val lastError = (state as? RecordingState.Idle)?.lastError
        if (lastError != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(id = lastError.messageRes()),
                    modifier = Modifier.weight(1F),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
                if (lastError.offersFolderChoiceBeside(folderLabel)) {
                    TextButton(onClick = folderPicker::launch) {
                        Text(text = stringResource(id = R.string.app_recording_choose_folder), maxLines = 1)
                    }
                }
                IconButton(onClick = recordingController::clearLastError) {
                    Icon(
                        painter = painterResource(R.drawable.close_24px),
                        contentDescription = stringResource(id = R.string.app_recording_error_dismiss)
                    )
                }
            }
        }
    }
}

@Composable
private fun RecordingElapsed(startedAtElapsedRealtimeMs: Long, modifier: Modifier = Modifier) {
    val elapsedMs by produceState(initialValue = SystemClock.elapsedRealtime() - startedAtElapsedRealtimeMs, startedAtElapsedRealtimeMs) {
        while (true) {
            val elapsed = SystemClock.elapsedRealtime() - startedAtElapsedRealtimeMs
            value = elapsed
            delay(1_000L - elapsed.coerceAtLeast(0L) % 1_000L)
        }
    }
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(color = MaterialTheme.colorScheme.error, shape = CircleShape)
        )
        Text(
            text = formatRecordingElapsed(elapsedMs),
            modifier = Modifier.padding(start = 6.dp),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.titleMedium
        )
    }
}
