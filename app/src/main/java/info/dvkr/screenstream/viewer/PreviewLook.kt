package info.dvkr.screenstream.viewer

import androidx.annotation.StringRes
import info.dvkr.screenstream.R

/**
 * The open preview as its hosts draw it. [hadFrame]: this preview has shown a picture. [videoWidth] and [videoHeight]: 0 before the
 * first frame. [audioAvailable]: audio packets reach the running attempt. [audioAbsent]: the running attempt has played
 * [StreamPreviewController.NO_SOUND_AFTER_MS] without audio.
 */
internal data class PreviewUi(
    val streamId: String,
    val name: String,
    val phase: PreviewPhase,
    val hadFrame: Boolean,
    val videoWidth: Int,
    val videoHeight: Int,
    val audioAvailable: Boolean,
    val audioEnabled: Boolean,
    val audioAbsent: Boolean = false
)

/** [UNAVAILABLE]: no audio has reached the running attempt yet; [ABSENT]: it has played without. Only [MUTED] and [ON] switch. */
internal enum class SoundButton {
    UNAVAILABLE, ABSENT, MUTED, ON;

    val enabled: Boolean get() = this == MUTED || this == ON

    /** What the button does, or that the stream has no sound. */
    @get:StringRes
    val description: Int
        get() = when (this) {
            UNAVAILABLE, MUTED -> R.string.app_preview_sound_on
            ABSENT -> R.string.app_preview_no_sound
            ON -> R.string.app_preview_sound_off
        }
}

/** A text of the preview, the same in every host: a string, with the codec's name where it has a place for one. */
internal data class PreviewText(@param:StringRes val id: Int, val codec: String? = null)

internal val CloseMessage.text: PreviewText
    get() = when (this) {
        CloseMessage.NoAccess -> PreviewText(R.string.app_preview_no_access)
        CloseMessage.StreamGone -> PreviewText(R.string.app_preview_stream_gone)
        is CloseMessage.NoDecoder -> if (codec != null) PreviewText(R.string.app_preview_no_decoder, codec) else PreviewText(R.string.app_preview_codec_unsupported)
        is CloseMessage.Overloaded -> PreviewText(R.string.app_preview_overloaded, codec)
        CloseMessage.PlayerUnavailable -> PreviewText(R.string.app_preview_unavailable)
        CloseMessage.UnsupportedAddress -> PreviewText(R.string.app_preview_unsupported_address)
    }

internal sealed interface PreviewStatus {
    data object Connecting : PreviewStatus
    data class Stopped(val reason: StopReasonText?) : PreviewStatus
    data class Message(val message: CloseMessage) : PreviewStatus
}

internal val PreviewStatus.text: PreviewText
    get() = when (this) {
        PreviewStatus.Connecting -> PreviewText(R.string.app_preview_connecting)
        is PreviewStatus.Stopped -> PreviewText(reason?.text ?: R.string.app_preview_stream_stopped)
        is PreviewStatus.Message -> message.text
    }

/** [picture]: the surface shows this preview's picture, the last frame included; otherwise the host covers it. */
internal data class PreviewLook(
    val picture: Boolean,
    val progress: Boolean,
    val status: PreviewStatus?,
    val autoHideControls: Boolean,
    val sound: SoundButton
) {
    companion object {
        fun of(ui: PreviewUi): PreviewLook {
            val sound = when {
                ui.audioAvailable -> if (ui.audioEnabled) SoundButton.ON else SoundButton.MUTED
                ui.audioAbsent -> SoundButton.ABSENT
                else -> SoundButton.UNAVAILABLE
            }
            return when (val phase = ui.phase) {
                is PreviewPhase.Connecting, is PreviewPhase.Reconnecting -> PreviewLook(ui.hadFrame, true, PreviewStatus.Connecting, false, sound)
                is PreviewPhase.Playing -> PreviewLook(true, false, null, true, sound)
                is PreviewPhase.Stopped -> PreviewLook(ui.hadFrame, false, PreviewStatus.Stopped(phase.reason), false, sound)
                is PreviewPhase.Closed -> PreviewLook(false, false, phase.message?.let(PreviewStatus::Message), false, sound)
            }
        }
    }
}
