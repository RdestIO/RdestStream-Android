package info.dvkr.screenstream.ui.tabs.settings.app

import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.overlay.launchOverlayPermissionSettings
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.ui.tabs.settings.app.common.SettingActionRow
import info.dvkr.screenstream.ui.tabs.settings.app.common.SettingSwitchRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@RequiresApi(Build.VERSION_CODES.O)
@Composable
internal fun FloatingButtonRows(
    modifier: Modifier = Modifier,
    appSettings: AppSettings = koinInject(),
    pairingSettings: PairingSettings = koinInject(),
    scope: CoroutineScope = rememberCoroutineScope()
) {
    val context = LocalContext.current
    val settingsData = appSettings.data.collectAsStateWithLifecycle()
    val pairingData = pairingSettings.data.collectAsStateWithLifecycle()

    val canDrawOverlays = remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { canDrawOverlays.value = Settings.canDrawOverlays(context) }

    val paired = pairingData.value.deviceToken.isNotBlank()

    val launchOverlayPermissionSettings = { context.launchOverlayPermissionSettings() }

    Column(modifier = modifier) {
        SettingSwitchRow(
            checked = settingsData.value.floatingButtonEnabled,
            iconRes = R.drawable.stream_24px,
            title = stringResource(id = R.string.app_pref_floating_button),
            // The second line is the honest disclosure of the boot autostart: with this switch on, the
            // app starts itself after a reboot to put the bubble back (BootCompletedReceiver). This
            // switch IS the control for that - there is deliberately no separate autostart toggle.
            summary = if (paired) {
                stringResource(id = R.string.app_pref_floating_button_summary) +
                        "\n" + stringResource(id = R.string.app_pref_floating_button_autostart)
            } else {
                stringResource(id = R.string.app_pref_floating_button_unpaired)
            },
            onValueChange = { enabled ->
                if (enabled && canDrawOverlays.value.not()) {
                    launchOverlayPermissionSettings.invoke()
                } else if (settingsData.value.floatingButtonEnabled != enabled) {
                    // Enabling the feature also restores a mic button that was
                    // dismissed by dragging it to the close target.
                    scope.launch {
                        appSettings.updateData {
                            copy(
                                floatingButtonEnabled = enabled,
                                floatingMicButtonEnabled = if (enabled) true else floatingMicButtonEnabled
                            )
                        }
                    }
                }
            },
            enabled = paired
        )

        if (canDrawOverlays.value.not()) {
            SettingActionRow(
                iconRes = R.drawable.privacy_tip_24px,
                title = stringResource(id = R.string.app_pref_floating_button_permission),
                summary = stringResource(id = R.string.app_pref_floating_button_permission_summary),
                onClick = launchOverlayPermissionSettings
            )
        }
    }
}
