package info.dvkr.screenstream.pairing

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.webrtc.settings.WebRtcSettings

/**
 * Writes what the server returns for this device: the pairing, and the publish settings of both streaming modules. Each store seals its
 * secret with its own key, so one can fail while the others write.
 */
internal class PairingWriter(
    private val pairingSettings: PairingSettings,
    private val rtspSettings: RtspSettings,
    private val webRtcSettings: WebRtcSettings
) {

    /**
     * Pairs through [request] and [save]s its answer: a typed [baseUrl] becomes a known server only with the token the server returned
     * (the QR flow asks before it pairs with an unknown one). Throws what [request] or [save] throw.
     */
    suspend fun pair(baseUrl: String, request: suspend () -> PairResponse): PairResponse = request().also { save(baseUrl, it) }

    /**
     * Stores a new pairing with [baseUrl] and configures both modules. Throws [PairingApiError.NotStored] when a store cannot write; what
     * was written is cleared again first, so the device is not left paired without its publish settings.
     */
    suspend fun save(baseUrl: String, response: PairResponse) {
        val paired = pairingSettings.updateData {
            copy(
                serverBaseUrl = baseUrl,
                deviceToken = response.deviceToken,
                streamName = response.stream.name,
                streamPath = response.stream.path,
                streamId = response.stream.id,
                pairedAt = System.currentTimeMillis()
            )
        }
        if (paired && applyStreamSettings(response.stream)) return
        if (paired && !clear()) XLog.e(getLog("save", "Pairing written but not cleared after a failed write"))
        throw PairingApiError.NotStored()
    }

    /** The server's current configuration for the paired stream. False when a store could not write it. */
    suspend fun refresh(stream: PairedStream): Boolean {
        val stored = pairingSettings.updateData { copy(streamName = stream.name, streamPath = stream.path, streamId = stream.id) }
        return applyStreamSettings(stream) && stored
    }

    /** Unpairs and removes the publish settings. False when a store could not write. */
    suspend fun clear(): Boolean {
        val pairing = pairingSettings.updateData {
            copy(
                deviceToken = PairingSettings.Default.DEVICE_TOKEN,
                streamName = PairingSettings.Default.STREAM_NAME,
                streamPath = PairingSettings.Default.STREAM_PATH,
                pairedAt = PairingSettings.Default.PAIRED_AT,
                streamId = PairingSettings.Default.STREAM_ID
            )
        }
        val rtsp = rtspSettings.updateData { copy(serverAddress = RtspSettings.Default.SERVER_ADDRESS) }
        val webRtc = webRtcSettings.updateData {
            copy(whipUrl = WebRtcSettings.Default.WHIP_URL, username = WebRtcSettings.Default.USERNAME, password = WebRtcSettings.Default.PASSWORD)
        }
        return pairing && rtsp && webRtc
    }

    private suspend fun applyStreamSettings(stream: PairedStream): Boolean {
        // Both modules are configured on every pair/refresh, so with debug options on the user can switch between them.
        val rtsp = rtspSettings.updateData {
            copy(
                mode = RtspSettings.Values.Mode.CLIENT,
                // RTSPS only: the server's rtsps_url when its scheme is rtsps (in any case), else the default, an address nothing
                // publishes to. Either way a plain rtsp:// address stored by an earlier build is replaced.
                serverAddress = stream.rtspsUrl.takeIf { it.startsWith("rtsps://", ignoreCase = true) } ?: RtspSettings.Default.SERVER_ADDRESS,
                // The client sends RTSPS media interleaved in the TLS stream whatever this says; stored as TCP to match.
                clientProtocol = RtspSettings.Values.ProtocolPolicy.TCP
            )
        }
        if (!rtsp) return false

        // WHIP config. Older servers omit whip_url; in that case leave WebRtc unconfigured so the user
        // falls back to RTSP (WebRtc start surfaces a "not configured" error until a newer server pairs).
        if (stream.whipUrl.isBlank()) return true
        return webRtcSettings.updateData { copy(whipUrl = stream.whipUrl, username = stream.publishUsername, password = stream.publishPassword) }
    }
}
