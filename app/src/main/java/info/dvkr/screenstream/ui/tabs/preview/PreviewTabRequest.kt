package info.dvkr.screenstream.ui.tabs.preview

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The browser's return from logging in or out: the app shows the Preview tab. */
internal class PreviewTabRequest {

    private val _requestFlow = MutableStateFlow(false)
    internal val requestFlow: StateFlow<Boolean> = _requestFlow.asStateFlow()

    internal fun request() {
        _requestFlow.value = true
    }

    internal fun consume() {
        _requestFlow.value = false
    }
}
