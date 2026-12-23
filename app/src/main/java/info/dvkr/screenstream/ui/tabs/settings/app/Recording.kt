package info.dvkr.screenstream.ui.tabs.settings.app

import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.localrecording.RecordingFolderLabel
import info.dvkr.screenstream.localrecording.folderSettingError
import info.dvkr.screenstream.localrecording.messageRes
import info.dvkr.screenstream.overlay.launchOverlayPermissionSettings
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingState
import info.dvkr.screenstream.ui.recording.rememberRecordingFolderLabel
import info.dvkr.screenstream.ui.recording.rememberRecordingFolderPicker
import info.dvkr.screenstream.ui.tabs.settings.app.common.SettingActionRow
import info.dvkr.screenstream.ui.tabs.settings.app.common.SettingSwitchRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * "Recording": the folder recordings go to, the record bubble's switch, the way into the Recordings screen and the upload
 * mode. Shown only where recording is supported.
 */
@Composable
internal fun RecordingRows(
    onOpenRecordings: () -> Unit,
    onShowUploadModeDetail: () -> Unit,
    modifier: Modifier = Modifier,
    appSettings: AppSettings = koinInject(),
    pairingSettings: PairingSettings = koinInject(),
    recordingController: RecordingController = koinInject(),
    scope: CoroutineScope = rememberCoroutineScope()
) {
    val settingsData = appSettings.data.collectAsStateWithLifecycle()
    val pairingData = pairingSettings.data.collectAsStateWithLifecycle()
    val recordingState = recordingController.state.collectAsStateWithLifecycle()
    val folderLabel = rememberRecordingFolderLabel(settingsData.value.recordingFolderUri)
    val folderPicker = rememberRecordingFolderPicker(appSettings)

    val paired = pairingData.value.deviceToken.isNotBlank()
    val folderError = folderSettingError(recordingState.value, folderLabel.value)

    val context = LocalContext.current
    val canDrawOverlays = remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { canDrawOverlays.value = Settings.canDrawOverlays(context) }

    Column(modifier = modifier) {
        Text(
            text = stringResource(id = R.string.app_pref_recording),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.titleSmall
        )

        SettingActionRow(
            iconRes = R.drawable.folder_24px,
            title = stringResource(id = R.string.app_pref_recording_folder),
            summary = if (folderError != null) stringResource(id = folderError.messageRes()) else when (val label = folderLabel.value) {
                RecordingFolderLabel.Unknown -> ""
                RecordingFolderLabel.NotChosen -> stringResource(id = R.string.app_pref_recording_folder_none)
                is RecordingFolderLabel.Chosen -> label.name
            },
            onClick = folderPicker::launch,
            // The running recording keeps writing into the folder it started in: its grant must not be given back.
            enabled = recordingState.value is RecordingState.Idle
        )

        SettingSwitchRow(
            checked = settingsData.value.floatingRecButtonEnabled,
            iconRes = R.drawable.radio_button_checked_24px,
            title = stringResource(id = R.string.app_pref_floating_rec_button),
            // Same disclosure as the stream button's switch: either switch brings the app back after a reboot.
            summary = if (paired) stringResource(id = R.string.app_pref_floating_button_autostart)
            else stringResource(id = R.string.app_pref_floating_button_unpaired),
            onValueChange = { enabled ->
                if (enabled && canDrawOverlays.value.not()) {
                    context.launchOverlayPermissionSettings()
                } else if (settingsData.value.floatingRecButtonEnabled != enabled) {
                    scope.launch { appSettings.updateData { copy(floatingRecButtonEnabled = enabled) } }
                }
            },
            enabled = paired
        )

        SettingActionRow(
            iconRes = R.drawable.video_library_24px,
            title = stringResource(id = R.string.app_recordings_title),
            summary = null,
            onClick = onOpenRecordings
        )

        RecordingUploadModeRow(mode = settingsData.value.recordingUploadMode, onShowDetail = onShowUploadModeDetail)
    }
}
