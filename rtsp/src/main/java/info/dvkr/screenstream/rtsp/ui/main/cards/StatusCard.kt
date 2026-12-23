package info.dvkr.screenstream.rtsp.ui.main.cards

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.rtsp.R
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.ui.RtspClientStatus
import info.dvkr.screenstream.rtsp.ui.RtspError
import info.dvkr.screenstream.rtsp.ui.main.mode.ClientMode

@Composable
internal fun StatusCard(
    clientStatus: RtspClientStatus,
    error: RtspError?,
    reconnectAttempt: Int,
    reconnectError: RtspError.ClientError?,
    settingsLoaded: Boolean,
    settings: RtspSettings.Data,
    modifier: Modifier = Modifier,
) {
    ElevatedCard(modifier = modifier) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.06f),
                tonalElevation = 0.dp
            ) {
                Text(
                    text = stringResource(id = R.string.rtsp_stream_status),
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
                    style = MaterialTheme.typography.titleMedium
                )
            }

            HorizontalDivider(modifier = Modifier.fillMaxWidth())

            ClientMode(
                clientStatus = clientStatus,
                error = error,
                reconnectAttempt = reconnectAttempt,
                reconnectError = reconnectError,
                settingsLoaded = settingsLoaded,
                settings = settings,
                modifier = Modifier.padding(top = 16.dp)
            )
        }
    }
}
