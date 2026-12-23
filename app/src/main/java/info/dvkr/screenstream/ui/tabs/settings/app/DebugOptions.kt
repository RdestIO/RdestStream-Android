package info.dvkr.screenstream.ui.tabs.settings.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.localrecording.CaptureLock
import info.dvkr.screenstream.ui.tabs.settings.app.common.SettingSwitchRow
import info.dvkr.screenstream.update.AppUpdateController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/** The switch changes the streaming module and the encoders, so it waits for a held capture to end. */
internal fun debugOptionsSwitchable(captureLock: CaptureLock?): Boolean = captureLock == null

@Composable
internal fun DebugOptionsRow(
    modifier: Modifier = Modifier,
    appSettings: AppSettings = koinInject(),
    appUpdateController: AppUpdateController = koinInject(),
    scope: CoroutineScope = rememberCoroutineScope()
) {
    val settingsData = appSettings.data.collectAsStateWithLifecycle()
    val captureLock = appUpdateController.captureLock.collectAsStateWithLifecycle()
    val switchable = debugOptionsSwitchable(captureLock.value)
    LaunchedEffect(switchable) { XLog.i(getLog("DebugOptions", "switchable=$switchable")) }

    SettingSwitchRow(
        checked = settingsData.value.debugOptionsEnabled,
        iconRes = R.drawable.settings_24px,
        title = stringResource(id = R.string.app_pref_debug_options),
        summary = stringResource(id = R.string.app_pref_debug_options_summary),
        onValueChange = { enabled ->
            if (settingsData.value.debugOptionsEnabled != enabled) {
                scope.launch { appSettings.updateData { copy(debugOptionsEnabled = enabled) } }
            }
        },
        modifier = modifier,
        enabled = switchable
    )
}
