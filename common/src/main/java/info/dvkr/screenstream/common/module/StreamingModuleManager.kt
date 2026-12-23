package info.dvkr.screenstream.common.module

import android.content.Context
import android.os.Looper
import androidx.annotation.MainThread
import androidx.compose.runtime.Immutable
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Immutable
public class StreamingModuleManager(
    modules: List<StreamingModule>,
    private val appSettings: AppSettings,
    /**
     * Where the one-shot "repair a selection that is not one of ours" job below runs. Dispatchers.Default,
     * not Main: it only reads a flow and writes a setting (the write hops to IO inside `updateData`), and
     * this manager is also constructed from non-UI components. A parameter so the unit tests can drive that
     * job step by step instead of racing it.
     */
    initScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {

    @JvmField
    public val modules: List<StreamingModule> = modules.sortedByDescending { it.priority }

    private fun hasModule(id: StreamingModule.Id): Boolean = modules.any { it.id == id }

    /**
     * The module that runs: with debug options off the highest-priority one, whatever is stored; with them on, the stored
     * selection. Nothing before the settings load, as the defaults' "off" is not the operator's.
     * Each update only triggers [selectedModuleId], which reads `loaded` before `data`; the settings publish `data` before
     * `loaded`, so a loaded state is never decided on the defaults.
     */
    public val selectedModuleIdFlow: Flow<StreamingModule.Id> =
        combine(appSettings.loaded, appSettings.data) { _, _ -> selectedModuleId() }
            .filterNotNull().distinctUntilChanged()

    /** [selectedModuleIdFlow]'s decision on the current settings; `null` where the flow publishes nothing. */
    public fun selectedModuleId(): StreamingModule.Id? = effectiveModuleId(appSettings.loaded.value, appSettings.data.value)

    private fun effectiveModuleId(loaded: Boolean, data: AppSettings.Data): StreamingModule.Id? = when {
        loaded.not() -> null
        data.debugOptionsEnabled.not() -> modules.first().id
        hasModule(data.streamingModule) -> data.streamingModule
        else -> null
    }

    /** Writes the stored selection, which runs only with debug options on. */
    public suspend fun selectStreamingModule(moduleId: StreamingModule.Id) {
        appSettings.updateData { copy(streamingModule = moduleId) }
    }

    private val _activeModuleStateFlow = MutableStateFlow<StreamingModule?>(null)
    public val activeModuleStateFlow: StateFlow<StreamingModule?>
        get() = _activeModuleStateFlow.asStateFlow()

    init {
        // A configuration error, and knowable without reading anything: fail where it is caused.
        if (this.modules.isEmpty()) throw IllegalStateException("No streaming module available")

        // Pick a default only for a selection that REALLY is not one of ours. appSettings.data starts
        // out as the compiled-in defaults (streamingModule = "_NONE_") and only later carries what is
        // stored, so acting on it synchronously - as the previous runBlocking did - would rewrite an
        // operator's WEBRTC choice to RTSP every time this manager happened to be built before the
        // first disk read: on a boot-started process, every time. Waiting costs nothing, because
        // selectedModuleIdFlow publishes nothing before the load either.
        initScope.launch {
            appSettings.loaded.first { it }
            val currentModuleId = appSettings.data.value.streamingModule
            if (hasModule(currentModuleId).not()) {
                val defaultModuleId = this@StreamingModuleManager.modules.first().id
                selectStreamingModule(defaultModuleId)
                XLog.i(this@StreamingModuleManager.getLog("init", "Set module: $defaultModuleId"))
            } else {
                XLog.d(this@StreamingModuleManager.getLog("init", "Keeping stored module: $currentModuleId"))
            }
        }
    }

    public fun isActive(id: StreamingModule.Id): Boolean {
        require(hasModule(id)) { "No streaming module found: $id" }

        val isActive = _activeModuleStateFlow.value?.id == id

        XLog.d(getLog("isActive", "$id: $isActive"))

        return isActive
    }

    @MainThread
    public suspend fun startModule(id: StreamingModule.Id, context: Context) {
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }
        require(hasModule(id)) { "No streaming module found: $id" }

        XLog.d(getLog("startModule", "$id"))

        if (isActive(id)) {
            XLog.i(getLog("startModule", "Streaming module already active: $id."))
            return
        }

        stopModule()

        modules.first { it.id == id }.let { module ->
            module.startModule(context)
            _activeModuleStateFlow.value = module
        }
    }

    @MainThread
    public suspend fun stopModule(id: StreamingModule.Id? = _activeModuleStateFlow.value?.id) {
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        if (id == null) {
            XLog.d(getLog("stopModule", "No module specified. Ignoring"))
            return
        }

        modules.firstOrNull { it.id == id }?.let { module ->
            XLog.d(getLog("stopModule", "${module.id}"))
            module.stopModule()
            if (_activeModuleStateFlow.value?.id == module.id) {
                _activeModuleStateFlow.value = null
            }
        } ?: XLog.d(getLog("stopModule", "Module $id not found. Ignoring"))
    }
}