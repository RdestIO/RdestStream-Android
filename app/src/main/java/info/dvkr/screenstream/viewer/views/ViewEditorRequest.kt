package info.dvkr.screenstream.viewer.views

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface EditorTarget {
    data object New : EditorTarget

    data class Edit(val viewId: String, val name: String) : EditorTarget
}

internal enum class EditorResult { SAVED, VIEW_GONE }

/** The view editor over the whole app while [target] is set; how it closed goes to [results]. */
internal class ViewEditorRequest {

    private val mutableTarget = MutableStateFlow<EditorTarget?>(null)
    private val mutableResults = MutableSharedFlow<EditorResult>(extraBufferCapacity = 8)

    val target: StateFlow<EditorTarget?> = mutableTarget.asStateFlow()

    val results: SharedFlow<EditorResult> = mutableResults.asSharedFlow()

    /** Ignored while the editor is open. */
    fun open(target: EditorTarget) {
        mutableTarget.compareAndSet(null, target)
    }

    fun close(result: EditorResult? = null) {
        if (mutableTarget.value == null) return
        mutableTarget.value = null
        if (result != null) mutableResults.tryEmit(result)
    }
}
