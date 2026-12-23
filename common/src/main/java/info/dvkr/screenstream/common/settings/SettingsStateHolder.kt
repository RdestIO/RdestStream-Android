package info.dvkr.screenstream.common.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holds the current settings value together with the [loaded] flag that says whether that value came
 * from disk or is still the compiled-in default. Shared by every DataStore-backed settings store so
 * the ordering guarantee below exists in exactly one place.
 *
 * @param initial the compiled-in defaults, published until the first [publish].
 */
public class SettingsStateHolder<T>(initial: T) : LoadableSettings {

    private val _data: MutableStateFlow<T> = MutableStateFlow(initial)
    public val data: StateFlow<T> = _data.asStateFlow()

    private val _loaded: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /**
     * Publishes a value that came from the store.
     *
     * The write order is load-bearing and MUST NOT be swapped: [data] is updated first and [loaded]
     * only afterwards, because a collector of [loaded] is resumed by that second write and then
     * reads `data.value`. Flipping the flag first would hand such a collector the default value
     * while telling it the settings are loaded - precisely the bug this class exists to prevent.
     */
    public fun publish(value: T) {
        _data.value = value
        _loaded.value = true
    }
}
