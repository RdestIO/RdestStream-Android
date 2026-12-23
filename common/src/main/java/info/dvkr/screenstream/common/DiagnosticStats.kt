package info.dvkr.screenstream.common

import android.util.Log

/**
 * The switch of the diagnostic counters RECSTAT, STREAMSTAT, RECENC and PREVIEWSTAT: on while [TAG] is loggable at DEBUG, off by default.
 * On: `adb shell setprop log.tag.RdestStats DEBUG`. Off: `adb shell setprop log.tag.RdestStats ""`.
 *
 * Read once per run of the WebRTC module's service (RECSTAT, STREAMSTAT), per recording file (RECENC) and per preview connection
 * (PREVIEWSTAT): a change applies from the next one.
 */
public object DiagnosticStats {
    public const val TAG: String = "RdestStats"

    public fun enabled(): Boolean = enabled(Log::isLoggable)

    internal fun enabled(isLoggable: (String, Int) -> Boolean): Boolean = runCatching { isLoggable(TAG, Log.DEBUG) }.getOrDefault(false)
}
