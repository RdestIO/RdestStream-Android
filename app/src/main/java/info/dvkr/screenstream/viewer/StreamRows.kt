package info.dvkr.screenstream.viewer

import androidx.annotation.StringRes
import info.dvkr.screenstream.R
import info.dvkr.screenstream.auth.ServerAddress
import info.dvkr.screenstream.pairing.PairingSettings
import java.text.Collator
import java.util.Locale

/** The web panel's words for why a stream stopped. */
internal enum class StopReasonText(@field:StringRes val text: Int) {
    DEVICE_STOP(R.string.app_preview_stop_device_stop),
    PANEL_STOP(R.string.app_preview_stop_panel_stop),
    SYSTEM_STOP(R.string.app_preview_stop_system_stop),
    USB_GRABBER_LOST(R.string.app_preview_stop_usb_grabber_lost),
    DEVICE_ERROR(R.string.app_preview_stop_device_error),
    UNPAIRED(R.string.app_preview_stop_unpaired),
    NO_SIGNAL(R.string.app_preview_stop_no_signal),
    NO_SIGNAL_EXTERNAL(R.string.app_preview_stop_no_signal_external);

    companion object {
        /** Null without a code and for a code the app does not know. */
        fun of(code: String?, kind: String): StopReasonText? = when (code) {
            "device_stop" -> DEVICE_STOP
            "panel_stop" -> PANEL_STOP
            "system_stop" -> SYSTEM_STOP
            "usb_grabber_lost" -> USB_GRABBER_LOST
            "device_error" -> DEVICE_ERROR
            "unpaired" -> UNPAIRED
            "no_signal" -> if (kind == "external") NO_SIGNAL_EXTERNAL else NO_SIGNAL
            else -> null
        }
    }
}

/** [stopReason] only for a stream that is not live; [thisDevice] for the stream this app is paired to publish. */
internal data class StreamRow(
    val id: String,
    val name: String,
    val team: String?,
    val live: Boolean,
    val stopReason: StopReasonText?,
    val thisDevice: Boolean
)

internal object StreamRows {

    /** One row per stream id, the first the server lists. Live streams first, then by name in [locale]'s alphabetical order, then by id. */
    fun build(streams: List<ViewerStream>, sessionServer: String, pairing: PairingSettings.Data, locale: Locale): List<StreamRow> {
        val collator = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
        val pairedHere = pairing.deviceToken.isNotBlank() && ServerAddress.same(pairing.serverBaseUrl, sessionServer)
        return streams
            .distinctBy { it.id }
            .sortedWith(compareByDescending<ViewerStream> { it.online }.thenBy(collator) { it.name }.thenBy { it.id })
            .map { stream ->
                StreamRow(
                    id = stream.id,
                    name = stream.name,
                    team = stream.team?.name,
                    live = stream.online,
                    stopReason = if (stream.online) null else StopReasonText.of(stream.stopReason, stream.kind),
                    thisDevice = pairedHere && ((pairing.streamId.isNotBlank() && stream.id == pairing.streamId) ||
                            (pairing.streamPath.isNotBlank() && stream.path == pairing.streamPath))
                )
            }
    }
}
