package info.dvkr.screenstream.common.update

/**
 * The two decisions of the in-app update feature that must never depend on Android: "is the build the
 * server offers newer than the one installed?" and "may we check again yet?".
 *
 * Pure and total: no input makes either function throw, because both are called from a controller
 * whose contract is to never throw into its callers.
 */
public object UpdatePolicy {

    /** Automatic checks run at most once per 24 h (approved product decision). Manual "check now" ignores it. */
    public const val CHECK_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L

    /**
     * True only when the offered build is strictly newer than the installed one.
     *
     * Version CODES decide whenever both are known (> 0): they are monotonic by construction, while
     * version names are marketing strings. When either code is missing — `version_code` is 0 when the
     * server could not parse it out of the APK, and [installedCode] is 0 when PackageManager failed —
     * the dotted-numeric names decide instead, compared segment by segment as NUMBERS, so 1.10.0 is
     * correctly newer than 1.9.9 (a string compare would say the opposite).
     *
     * Returns false whenever it cannot tell: equal versions, an older offer, or a name that is not
     * purely dotted-numeric ("1.3.0-beta", "", "v1.3"). Refusing to guess is the safe direction — the
     * worst case is a missed update banner, not an unnecessary APK download and install prompt.
     */
    public fun isNewer(installedCode: Long, installedName: String, availableCode: Int, availableName: String): Boolean {
        if (installedCode > 0L && availableCode > 0) return availableCode.toLong() > installedCode

        val installed = parseDottedVersion(installedName) ?: return false
        val available = parseDottedVersion(availableName) ?: return false
        return compareDotted(available, installed) > 0
    }

    /**
     * True when an automatic check may run now.
     *
     * Due when never checked ([lastCheckAtMs] <= 0), when at least [intervalMs] has elapsed (the
     * boundary itself counts as due), and also when the stored timestamp lies in the FUTURE: the
     * timestamp is `System.currentTimeMillis()`, so a user changing the clock, a timezone/NTP
     * correction or a device restored from a backup could otherwise park the next check arbitrarily
     * far ahead and silently disable update checks for good.
     */
    public fun isCheckDue(lastCheckAtMs: Long, nowMs: Long, intervalMs: Long = CHECK_INTERVAL_MS): Boolean {
        if (lastCheckAtMs <= 0L) return true
        if (lastCheckAtMs > nowMs) return true
        return nowMs - lastCheckAtMs >= intervalMs
    }

    /** Null when [name] is not a non-empty, purely numeric, dot-separated version. */
    private fun parseDottedVersion(name: String): List<Long>? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val segments = trimmed.split('.')
        val numbers = ArrayList<Long>(segments.size)
        for (segment in segments) {
            // toLongOrNull accepts a leading '-', which a version segment never has, and returns null
            // on overflow - both must be rejected rather than compared.
            val number = segment.toLongOrNull() ?: return null
            if (number < 0L) return null
            numbers.add(number)
        }
        return numbers
    }

    /** Missing trailing segments count as 0, so 1.3 == 1.3.0 and 1.3.1 > 1.3. */
    private fun compareDotted(a: List<Long>, b: List<Long>): Int {
        for (index in 0 until maxOf(a.size, b.size)) {
            val left = a.getOrElse(index) { 0L }
            val right = b.getOrElse(index) { 0L }
            if (left != right) return if (left > right) 1 else -1
        }
        return 0
    }
}
