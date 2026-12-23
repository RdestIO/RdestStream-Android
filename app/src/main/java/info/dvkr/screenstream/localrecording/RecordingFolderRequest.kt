package info.dvkr.screenstream.localrecording

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The record bubble's way into the app when no folder is usable: Settings, scrolled to the recording folder row. */
internal class RecordingFolderRequest {

    private val _requestFlow = MutableStateFlow(false)
    internal val requestFlow: StateFlow<Boolean> = _requestFlow.asStateFlow()

    internal fun request() {
        _requestFlow.value = true
    }

    internal fun consume() {
        _requestFlow.value = false
    }
}
