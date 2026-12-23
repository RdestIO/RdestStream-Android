package info.dvkr.screenstream.remote

import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.recording.RecordingState

/** What a state poll during a publication reports (spec 5.5). [source] is null when it is not known. */
internal data class PublishReport(val source: VideoSourceType?, val localRecording: Boolean) {

    fun queryParameters(): List<Pair<String, String>> = buildList {
        if (source != null) add("source" to source.wireName())
        add("local_recording" to if (localRecording) "1" else "0")
    }

    /** [queryParameters] as `name=value`, with `source=none` for an unknown source. */
    fun describe(): String {
        val shown = if (source == null) listOf("source" to "none") + queryParameters() else queryParameters()
        return shown.joinToString(" ") { (name, value) -> "$name=$value" }
    }

    companion object {
        /** Before the settings store has loaded, [setting] is the default, not the user's choice. */
        fun sourceAtStart(loaded: Boolean, setting: VideoSourceType): VideoSourceType? = if (loaded) setting else null
    }
}

internal fun VideoSourceType.wireName(): String = when (this) {
    VideoSourceType.SCREEN -> "screen"
    VideoSourceType.USB_GRABBER -> "usb_grabber"
}

/** True while a file is open: [RecordingState.Starting] has none yet, [RecordingState.Stopping] is closing one. */
internal fun RecordingState.isLocalRecording(): Boolean = when (this) {
    is RecordingState.Idle, RecordingState.Starting -> false
    is RecordingState.Recording, RecordingState.Stopping -> true
}
