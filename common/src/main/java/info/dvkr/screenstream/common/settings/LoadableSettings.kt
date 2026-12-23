package info.dvkr.screenstream.common.settings

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * A settings store whose `data` StateFlow publishes the compiled-in DEFAULTS until DataStore has
 * actually read the file from disk. Anything that reads `data.value` (or acts on the FIRST emission)
 * at process start therefore risks seeing "feature off" / "not paired" for a store that on disk says
 * the opposite.
 *
 * As long as every start went through an Activity this was invisible: by the time a user could touch
 * anything, the first disk read had long since landed. A component that runs at process start - a
 * BOOT_COMPLETED receiver, or a Service started by one - has no such luxury, and acting on a
 * not-yet-loaded read there means silently discarding the operator's configuration.
 *
 * [loaded] is the signal that tells the two apart: it stays `false` while `data` is still the
 * defaults and flips to `true` once - and only once - `data` carries what the store really holds.
 * Implementations MUST publish the value before flipping this flag (see [SettingsStateHolder]), so a
 * reader that observes `loaded == true` can never then read a stale default.
 */
public interface LoadableSettings {

    /**
     * `false` while `data` is still the compiled-in defaults; `true` once `data` reflects the
     * persisted values. Never goes back to `false`.
     */
    public val loaded: StateFlow<Boolean>
}

/**
 * Suspends until the settings have been read from disk, at most [timeout].
 *
 * @return `true` when the settings are loaded (so reading `data.value` is meaningful), `false` when
 * the timeout elapsed first - in which case the caller must treat every setting as UNKNOWN and do
 * nothing rather than act on a default.
 */
public suspend fun LoadableSettings.awaitLoaded(timeout: Duration): Boolean =
    withTimeoutOrNull(timeout) { loaded.first { it } } != null
