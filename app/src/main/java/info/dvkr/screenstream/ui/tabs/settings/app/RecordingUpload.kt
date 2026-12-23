package info.dvkr.screenstream.ui.tabs.settings.app

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.settings.UploadMode
import info.dvkr.screenstream.ui.tabs.settings.app.common.SettingActionRow

@StringRes
internal fun UploadMode.labelRes(): Int = when (this) {
    UploadMode.MANUAL -> R.string.app_pref_recording_upload_manual
    UploadMode.AUTO_UNMETERED -> R.string.app_pref_recording_upload_auto_unmetered
    UploadMode.AUTO_ANY -> R.string.app_pref_recording_upload_auto_any
}

@Composable
internal fun RecordingUploadModeRow(
    mode: UploadMode,
    onShowDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingActionRow(
        iconRes = R.drawable.cloud_upload_24px,
        title = stringResource(id = R.string.app_pref_recording_upload),
        summary = stringResource(id = mode.labelRes()),
        onClick = onShowDetail,
        modifier = modifier
    )
}

@Composable
internal fun RecordingUploadModeDetail(
    headerContent: @Composable (String) -> Unit,
    mode: UploadMode,
    onModeSelected: (UploadMode) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        headerContent(stringResource(id = R.string.app_pref_recording_upload))

        Column(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .padding(vertical = 8.dp)
                .selectableGroup()
                .verticalScroll(rememberScrollState())
        ) {
            UploadMode.entries.forEach { option ->
                Row(
                    modifier = Modifier
                        .selectable(
                            selected = option == mode,
                            onClick = { if (option != mode) onModeSelected(option) },
                            role = Role.RadioButton
                        )
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .defaultMinSize(minHeight = 48.dp)
                        .minimumInteractiveComponentSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = option == mode, onClick = null)
                    Text(text = stringResource(id = option.labelRes()), modifier = Modifier.padding(start = 16.dp))
                }
            }
        }
    }
}
