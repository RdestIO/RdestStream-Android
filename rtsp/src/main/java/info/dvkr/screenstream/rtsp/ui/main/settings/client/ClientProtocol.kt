package info.dvkr.screenstream.rtsp.ui.main.settings.client

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import info.dvkr.screenstream.rtsp.R
import info.dvkr.screenstream.rtsp.internal.rtsp.mediaTransport
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.ui.main.settings.common.SelectionEditor
import info.dvkr.screenstream.rtsp.ui.main.settings.common.SettingValueRow

@Composable
internal fun ClientProtocolRow(
    enabled: Boolean,
    protocol: RtspSettings.Values.ProtocolPolicy,
    rtsps: Boolean,
    onDetailShow: () -> Unit
) {
    // An RTSPS session sends its media over TCP whatever the setting says: shown as TCP, and not selectable.
    SettingValueRow(
        enabled = enabled && rtsps.not(),
        iconRes = R.drawable.protocol_24px,
        title = stringResource(id = R.string.rtsp_pref_protocol),
        summary = stringResource(id = if (rtsps) R.string.rtsp_pref_protocol_rtsps else R.string.rtsp_pref_protocol_summary),
        valueText = mediaTransport(rtsps, protocol).name,
        onClick = onDetailShow
    )
}

@Composable
internal fun ClientProtocolEditor(
    protocol: RtspSettings.Values.ProtocolPolicy,
    onValueChange: (RtspSettings.Values.ProtocolPolicy) -> Unit
) {
    SelectionEditor(
        options = RtspSettings.Values.ProtocolPolicy.entries.map(RtspSettings.Values.ProtocolPolicy::name),
        selectedIndex = RtspSettings.Values.ProtocolPolicy.entries.indexOf(protocol),
        onValueChange = { index -> onValueChange(RtspSettings.Values.ProtocolPolicy.entries[index]) },
        description = stringResource(id = R.string.rtsp_pref_protocol_summary)
    )
}
