package info.dvkr.screenstream.rtsp.ui.main.mode

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.rtsp.R
import info.dvkr.screenstream.rtsp.internal.rtsp.isPublishAddress
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.ui.RtspClientStatus
import info.dvkr.screenstream.rtsp.ui.RtspError

/**
 * The status line's notice about the publish address while no stream runs, or null for the stream status. Nothing before the settings
 * are read: until then every device has the default address. An address whose Keystore key cannot be used now is named as such; no
 * address (pairing stores none when the server's `rtsps_url` is empty) points to WebRTC.
 */
@StringRes
internal fun addressNotice(loaded: Boolean, clientStatus: RtspClientStatus, settings: RtspSettings.Data): Int? = when {
    loaded.not() || (clientStatus != RtspClientStatus.IDLE && clientStatus != RtspClientStatus.ERROR) -> null
    settings.serverAddressReadable.not() -> R.string.rtsp_address_unreadable
    isPublishAddress(settings.serverAddress).not() -> R.string.rtsp_no_rtsps_address
    else -> null
}

@Composable
internal fun ClientMode(
    clientStatus: RtspClientStatus,
    error: RtspError?,
    reconnectAttempt: Int,
    reconnectError: RtspError.ClientError?,
    settingsLoaded: Boolean,
    settings: RtspSettings.Data,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.padding(horizontal = 12.dp)) {
        val statusMessage = addressNotice(settingsLoaded, clientStatus, settings)?.let { stringResource(it) } ?: when (clientStatus) {
            RtspClientStatus.ACTIVE -> stringResource(R.string.rtsp_connection_connected)
            RtspClientStatus.STARTING -> stringResource(R.string.rtsp_connection_connecting)

            RtspClientStatus.RECONNECTING ->
                stringResource(R.string.rtsp_connection_reconnecting, reconnectAttempt) +
                        (reconnectError?.let { " [" + stringResource(it.id) + "]" } ?: "")

            RtspClientStatus.IDLE -> stringResource(R.string.rtsp_connection_disconnected)
            RtspClientStatus.ERROR -> when (error) {
                is RtspError.ClientError.Failed -> stringResource(error.id) + (error.message?.let { " [$it]" } ?: "")
                is RtspError.UnknownError -> error.toString(LocalContext.current)
                is RtspError -> stringResource(error.id)
                else -> stringResource(R.string.rtsp_connection_error)
            }
        }

        val statusColor = when (clientStatus) {
            RtspClientStatus.ERROR -> MaterialTheme.colorScheme.error
            RtspClientStatus.ACTIVE -> MaterialTheme.colorScheme.primary
            RtspClientStatus.RECONNECTING -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }

        Text(
            text = statusMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = statusColor,
            modifier = Modifier.padding(vertical = 16.dp)
        )
    }
}
