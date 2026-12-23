package info.dvkr.screenstream.ui.tabs.settings.app

import android.content.Context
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.ui.tabs.settings.app.common.SettingActionRow
import info.dvkr.screenstream.ui.tabs.stream.usbGrabberChanges
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolution
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolutions
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

@Composable
internal fun UsbGrabberResolutionRow(
    resolution: String,
    onShowDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingActionRow(
        iconRes = R.drawable.aspect_ratio_24px,
        title = stringResource(id = R.string.app_pref_usb_grabber_resolution),
        summary = UsbGrabberResolution.parse(resolution)?.format() ?: stringResource(id = R.string.app_pref_usb_grabber_resolution_automatic),
        onClick = onShowDetail,
        modifier = modifier
    )
}

/**
 * "Automatic" plus the sizes the attached grabber offers. Without a readable grabber only "Automatic" and the stored
 * size are listed; a stored size the attached grabber does not offer stays listed, marked - automatic is used then.
 * The modules read the setting when a stream starts, so a change never touches a running stream.
 */
@Composable
internal fun UsbGrabberResolutionDetail(
    headerContent: @Composable (String) -> Unit,
    resolution: String,
    onResolutionSelected: (String) -> Unit
) {
    val context = LocalContext.current
    val offeredFlow = remember(context) { offeredResolutionsFlow(context.applicationContext) }
    val offered = offeredFlow.collectAsStateWithLifecycle(initialValue = null).value // null until the first read

    val preferred = UsbGrabberResolution.parse(resolution)
    val available = offered?.resolutions?.available.orEmpty()
    val automatic = offered?.resolutions?.automatic
    val options: List<UsbGrabberResolution?> = buildList { // null is "Automatic"
        add(null)
        addAll(available)
        if (preferred != null && preferred !in available) add(preferred)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        headerContent(stringResource(id = R.string.app_pref_usb_grabber_resolution))

        Column(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .padding(vertical = 8.dp)
                .selectableGroup()
                .verticalScroll(rememberScrollState())
        ) {
            options.forEach { option ->
                Row(
                    modifier = Modifier
                        .selectable(
                            selected = option == preferred,
                            onClick = {
                                if (option != preferred) {
                                    onResolutionSelected(option?.format() ?: AppSettings.Default.USB_GRABBER_RESOLUTION)
                                }
                            },
                            role = Role.RadioButton
                        )
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .defaultMinSize(minHeight = 48.dp)
                        .minimumInteractiveComponentSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = option == preferred, onClick = null)
                    Column(modifier = Modifier.padding(start = 16.dp)) {
                        Text(
                            text = when {
                                option != null -> option.format()
                                automatic != null -> stringResource(R.string.app_pref_usb_grabber_resolution_automatic_size, automatic.format())
                                else -> stringResource(id = R.string.app_pref_usb_grabber_resolution_automatic)
                            }
                        )
                        if (option != null && available.isNotEmpty() && option !in available) {
                            Text(
                                text = stringResource(id = R.string.app_pref_usb_grabber_resolution_unavailable),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }

            if (offered != null && available.isEmpty()) {
                Text(
                    text = stringResource(id = R.string.app_pref_usb_grabber_resolution_no_grabber),
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Text(
                text = stringResource(id = R.string.app_pref_usb_grabber_resolution_next_start),
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

// Wraps the read so "read, nothing offered" (resolutions == null) differs from "not read yet" (no value at all).
private data class OfferedResolutions(val resolutions: UsbGrabberResolutions?)

// Re-read on plug/unplug and while shown, so the list fills in once the grabber is connected and permitted. Only the
// first read for a grabber touches USB; later ones are answered from memory (see UsbGrabberSource.readResolutions).
private fun offeredResolutionsFlow(context: Context): Flow<OfferedResolutions> = usbGrabberChanges(context)
    .map { OfferedResolutions(UsbGrabberSource.readResolutions(context)) }
    .flowOn(Dispatchers.IO)
    .distinctUntilChanged()
