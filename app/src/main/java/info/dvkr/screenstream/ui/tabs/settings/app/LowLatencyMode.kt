package info.dvkr.screenstream.ui.tabs.settings.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.webrtc.settings.WebRtcSettings
import info.dvkr.screenstream.ui.tabs.settings.app.common.SettingSwitchRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

// Weak-cellular (GSM) preset applied one-shot when the mode is toggled ON. The RTSP sliders remain the
// source of truth afterwards, so the user can still fine-tune resize/fps/bitrate without being trapped.
private const val PRESET_VIDEO_BITRATE_BITS: Int = 800_000
private const val PRESET_VIDEO_FPS: Int = 15
private const val PRESET_VIDEO_RESIZE_FACTOR: Float = 35F

@Composable
internal fun LowLatencyModeRow(
    modifier: Modifier = Modifier,
    appSettings: AppSettings = koinInject(),
    rtspSettings: RtspSettings = koinInject(),
    webRtcSettings: WebRtcSettings = koinInject(),
    scope: CoroutineScope = rememberCoroutineScope()
) {
    val settingsData = appSettings.data.collectAsStateWithLifecycle()

    SettingSwitchRow(
        checked = settingsData.value.lowLatencyMode,
        iconRes = R.drawable.stream_24px,
        title = stringResource(id = R.string.app_pref_low_latency_mode),
        summary = stringResource(id = R.string.app_pref_low_latency_mode_summary),
        onValueChange = { enabled ->
            if (settingsData.value.lowLatencyMode != enabled) {
                scope.launch {
                    appSettings.updateData { copy(lowLatencyMode = enabled) }
                    if (enabled) {
                        // One-shot: seed the weak-link preset into BOTH transports (RTSP: UDP + low params, UDP applying to a
                        // plain rtsp:// address only, see mediaTransport; WHIP/WebRTC: low params — WebRTC's own congestion
                        // control handles transport).
                        rtspSettings.updateData {
                            copy(
                                clientProtocol = RtspSettings.Values.ProtocolPolicy.UDP,
                                videoBitrateBits = PRESET_VIDEO_BITRATE_BITS,
                                videoFps = PRESET_VIDEO_FPS,
                                videoResizeFactor = PRESET_VIDEO_RESIZE_FACTOR
                            )
                        }
                        webRtcSettings.updateData {
                            copy(
                                videoBitrateBits = PRESET_VIDEO_BITRATE_BITS,
                                videoFps = PRESET_VIDEO_FPS,
                                videoResizeFactor = PRESET_VIDEO_RESIZE_FACTOR
                            )
                        }
                    } else {
                        // Keep TCP when the mode is off; leave the video sliders as the user tuned them.
                        rtspSettings.updateData { copy(clientProtocol = RtspSettings.Values.ProtocolPolicy.TCP) }
                    }
                }
            }
        },
        modifier = modifier
    )
}
