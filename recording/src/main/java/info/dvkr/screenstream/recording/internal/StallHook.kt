package info.dvkr.screenstream.recording.internal

import android.os.SystemClock
import android.util.Log

/**
 * Device-check switch that makes the writer behave as if storage stalled: while [TAG] is loggable, every sample write and every file
 * close first sleeps, 5 s at DEBUG, 20 s at VERBOSE. Off by default; only adb (or root) can set the property:
 * `adb shell setprop log.tag.RdestStall DEBUG` (or `VERBOSE`), off: `adb shell setprop log.tag.RdestStall ""`.
 *
 * A level set for every tag (`log.tag`, `persist.log.tag`) leaves it off: [CONTROL_TAG] must not be loggable at that level. The property
 * is read at most once per [CHECK_INTERVAL_MS]; unset, a call costs one clock read.
 */
internal class StallHook(
    private val isLoggable: (String, Int) -> Boolean = Log::isLoggable,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    internal companion object {
        internal const val TAG: String = "RdestStall"
        internal const val CONTROL_TAG: String = "RdestStallControl"
        internal const val CHECK_INTERVAL_MS: Long = 1_000L
        private const val DEBUG_STALL_MS = 5_000L
        private const val VERBOSE_STALL_MS = 20_000L
    }

    // Writer thread only.
    private var checkedAtMs: Long? = null
    private var stallMs = 0L

    /** Before a sample write or a file's close, on the writer thread. */
    fun beforeIo() {
        val now = nowMs()
        val checkedAt = checkedAtMs
        if (checkedAt == null || now - checkedAt >= CHECK_INTERVAL_MS) {
            checkedAtMs = now
            stallMs = read()
        }
        if (stallMs > 0) sleep(stallMs)
    }

    private fun read(): Long = runCatching {
        when {
            set(Log.VERBOSE) -> VERBOSE_STALL_MS
            set(Log.DEBUG) -> DEBUG_STALL_MS
            else -> 0L
        }
    }.getOrDefault(0L)

    private fun set(level: Int): Boolean = isLoggable(TAG, level) && isLoggable(CONTROL_TAG, level).not()
}
