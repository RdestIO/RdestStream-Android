package info.dvkr.screenstream.ui.recordings

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.localrecording.formatRecordingElapsed
import info.dvkr.screenstream.ui.recording.rememberRecordingFolderPicker
import info.dvkr.screenstream.upload.message
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The Recordings screen over the whole app while [RecordingsScreenRequest.isOpen]. */
@Composable
internal fun RecordingsScreenHost(modifier: Modifier = Modifier, request: RecordingsScreenRequest = koinInject()) {
    val isOpen = request.isOpen.collectAsStateWithLifecycle()
    if (isOpen.value) RecordingsScreen(onClose = request::close, modifier = modifier)
}

@Composable
private fun RecordingsScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RecordingsViewModel = koinViewModel(),
    appSettings: AppSettings = koinInject()
) {
    BackHandler(onBack = onClose)
    // Also fires on entering the composition in a resumed activity: one reload per open.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.reload() }

    val state = viewModel.state.collectAsStateWithLifecycle().value
    val folderPicker = rememberRecordingFolderPicker(appSettings)

    Surface(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(painter = painterResource(R.drawable.arrow_back_24px), contentDescription = stringResource(id = R.string.app_pref_back))
                }
                Text(
                    text = stringResource(id = R.string.app_recordings_title),
                    modifier = Modifier.padding(start = 16.dp),
                    fontSize = 18.sp,
                    style = MaterialTheme.typography.titleMedium
                )
            }

            if (state.serverUnsupported) {
                Text(
                    text = stringResource(id = R.string.app_upload_error_unsupported),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1F)
            ) {
                when {
                    state.folder == RecordingsViewModel.Folder.Loading ->
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))

                    state.folder == RecordingsViewModel.Folder.NotChosen ->
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(horizontal = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(text = stringResource(id = R.string.app_recording_error_no_folder), textAlign = TextAlign.Center)
                            TextButton(onClick = folderPicker::launch) {
                                Text(text = stringResource(id = R.string.app_recording_choose_folder))
                            }
                        }

                    state.rows.isEmpty() ->
                        Text(
                            text = stringResource(id = R.string.app_recordings_empty),
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(horizontal = 16.dp),
                            textAlign = TextAlign.Center
                        )

                    else -> LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(items = state.rows, key = { it.file.name }) { row ->
                            RecordingRowItem(
                                row = row,
                                canUpload = state.canUpload,
                                selected = row.file.name in state.selected,
                                onToggleSelected = { viewModel.toggleSelected(row.file.name) },
                                onSend = { viewModel.send(row) },
                                onCancel = { viewModel.cancel(row) },
                                onRetry = { viewModel.retry(row) }
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }

            if (state.selected.isNotEmpty()) {
                Button(
                    onClick = viewModel::sendSelected,
                    modifier = Modifier
                        .align(Alignment.End)
                        .padding(16.dp)
                ) {
                    Text(text = stringResource(id = R.string.app_recordings_send_selected, state.selected.size))
                }
            }
        }
    }
}

@Composable
private fun RecordingRowItem(
    row: RecordingRow,
    canUpload: Boolean,
    selected: Boolean,
    onToggleSelected: () -> Unit,
    onSend: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val dateFormatter = remember(locale) { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale) }
    val details = listOfNotNull(
        row.start.format(dateFormatter),
        row.durationMs?.let { formatRecordingElapsed(it) },
        Formatter.formatShortFileSize(context, row.file.sizeBytes)
    ).joinToString(separator = " · ")

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = if (canUpload) 4.dp else 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (canUpload) {
            // The same slot on every row keeps the names in one column.
            if (row.state == FileUploadState.NotSent) Checkbox(checked = selected, onCheckedChange = { onToggleSelected() })
            else Spacer(modifier = Modifier.size(48.dp))
        }

        Column(
            modifier = Modifier
                .weight(1F)
                .padding(end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(text = row.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Text(text = details, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            Text(
                text = when (val state = row.state) {
                    FileUploadState.NotSent -> stringResource(id = R.string.app_recordings_state_not_sent)
                    FileUploadState.Queued -> stringResource(id = R.string.app_recordings_state_queued)
                    is FileUploadState.Uploading -> stringResource(id = R.string.app_recordings_state_uploading, (state.fraction * 100).toInt())
                    FileUploadState.Sent -> stringResource(id = R.string.app_recordings_state_sent)
                    is FileUploadState.Failed ->
                        stringResource(id = R.string.app_recordings_state_failed, state.failure.message(context, state.detail))
                },
                color = if (row.state is FileUploadState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }

        if (canUpload) {
            when (row.state) {
                FileUploadState.NotSent -> TextButton(onClick = onSend) { Text(text = stringResource(id = R.string.app_recordings_send)) }
                FileUploadState.Queued, is FileUploadState.Uploading ->
                    TextButton(onClick = onCancel) { Text(text = stringResource(id = R.string.app_recordings_cancel)) }

                is FileUploadState.Failed -> TextButton(onClick = onRetry) { Text(text = stringResource(id = R.string.app_recordings_retry)) }
                FileUploadState.Sent -> Unit
            }
        }
    }
}
