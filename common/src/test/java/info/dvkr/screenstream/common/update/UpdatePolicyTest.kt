package info.dvkr.screenstream.common.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdatePolicyTest {

    // --- isNewer: version codes decide whenever both are known ------------------------------------

    @Test
    fun equalVersionsAreNotNewer() {
        assertFalse(UpdatePolicy.isNewer(installedCode = 20, installedName = "1.2.7", availableCode = 20, availableName = "1.2.7"))
    }

    @Test
    fun aHigherVersionCodeIsNewer() {
        assertTrue(UpdatePolicy.isNewer(installedCode = 20, installedName = "1.2.7", availableCode = 21, availableName = "1.3.0"))
    }

    @Test
    fun aLowerVersionCodeIsNotNewer() {
        assertFalse(UpdatePolicy.isNewer(installedCode = 21, installedName = "1.3.0", availableCode = 20, availableName = "1.2.7"))
    }

    @Test
    fun theVersionCodeWinsOverTheName() {
        // A rebuilt APK can carry a lower marketing name with a higher code; the code is the monotonic one.
        assertTrue(UpdatePolicy.isNewer(installedCode = 20, installedName = "9.9.9", availableCode = 21, availableName = "1.0.0"))
        assertFalse(UpdatePolicy.isNewer(installedCode = 21, installedName = "1.0.0", availableCode = 20, availableName = "9.9.9"))
    }

    // --- isNewer: fallback to dotted-numeric names ------------------------------------------------

    @Test
    fun missingServerCodeFallsBackToDottedNames() {
        // version_code == 0 means the server could not parse it out of the APK.
        assertTrue(UpdatePolicy.isNewer(installedCode = 20, installedName = "1.9.9", availableCode = 0, availableName = "1.10.0"))
        assertFalse(UpdatePolicy.isNewer(installedCode = 20, installedName = "1.10.0", availableCode = 0, availableName = "1.9.9"))
    }

    @Test
    fun missingInstalledCodeFallsBackToDottedNames() {
        assertTrue(UpdatePolicy.isNewer(installedCode = 0, installedName = "1.2.7", availableCode = 21, availableName = "1.3.0"))
        assertFalse(UpdatePolicy.isNewer(installedCode = 0, installedName = "1.3.0", availableCode = 21, availableName = "1.2.7"))
    }

    @Test
    fun dottedNamesCompareNumericallyNotLexicographically() {
        // The whole point of the fallback: "1.10.0" < "1.9.9" as strings, but 1.10.0 is the newer build.
        assertTrue(UpdatePolicy.isNewer(0, "1.9.9", 0, "1.10.0"))
        assertFalse(UpdatePolicy.isNewer(0, "1.10.0", 0, "1.9.9"))
        assertFalse(UpdatePolicy.isNewer(0, "1.10.0", 0, "1.10.0"))
    }

    @Test
    fun missingTrailingSegmentsCountAsZero() {
        assertFalse(UpdatePolicy.isNewer(0, "1.3", 0, "1.3.0"))
        assertFalse(UpdatePolicy.isNewer(0, "1.3.0", 0, "1.3"))
        assertTrue(UpdatePolicy.isNewer(0, "1.3", 0, "1.3.1"))
    }

    @Test
    fun malformedNamesNeverClaimAnUpdate() {
        // Cannot tell -> false, in both directions, for every shape of junk.
        assertFalse(UpdatePolicy.isNewer(0, "1.2.7", 0, "1.3.0-beta"))
        assertFalse(UpdatePolicy.isNewer(0, "1.2.7", 0, "v1.3.0"))
        assertFalse(UpdatePolicy.isNewer(0, "1.2.7", 0, ""))
        assertFalse(UpdatePolicy.isNewer(0, "", 0, "1.3.0"))
        assertFalse(UpdatePolicy.isNewer(0, "1.2.7", 0, "   "))
        assertFalse(UpdatePolicy.isNewer(0, "nightly", 0, "nightly-2"))
        assertFalse(UpdatePolicy.isNewer(0, "1.2.7", 0, "1..3"))
        assertFalse(UpdatePolicy.isNewer(0, "1.2.7", 0, "1.-3.0"))
        assertFalse(UpdatePolicy.isNewer(0, "1.2.7", 0, "99999999999999999999.0.0"))
    }

    @Test
    fun surroundingWhitespaceIsTolerated() {
        assertTrue(UpdatePolicy.isNewer(0, " 1.2.7 ", 0, " 1.3.0 "))
    }

    @Test
    fun negativeOrZeroCodesAreTreatedAsUnknown() {
        // Falls through to the names instead of comparing a bogus code.
        assertTrue(UpdatePolicy.isNewer(installedCode = -1, installedName = "1.2.7", availableCode = -5, availableName = "1.3.0"))
    }

    // --- isCheckDue -------------------------------------------------------------------------------

    @Test
    fun aNeverCheckedInstallIsDue() {
        assertTrue(UpdatePolicy.isCheckDue(lastCheckAtMs = 0L, nowMs = 1_700_000_000_000L, intervalMs = UpdatePolicy.CHECK_INTERVAL_MS))
    }

    @Test
    fun exactlyAtTheIntervalIsDue() {
        val last = 1_700_000_000_000L
        assertTrue(UpdatePolicy.isCheckDue(last, last + UpdatePolicy.CHECK_INTERVAL_MS, UpdatePolicy.CHECK_INTERVAL_MS))
    }

    @Test
    fun oneMillisecondBeforeTheIntervalIsNotDue() {
        val last = 1_700_000_000_000L
        assertFalse(UpdatePolicy.isCheckDue(last, last + UpdatePolicy.CHECK_INTERVAL_MS - 1, UpdatePolicy.CHECK_INTERVAL_MS))
    }

    @Test
    fun wellPastTheIntervalIsDue() {
        val last = 1_700_000_000_000L
        assertTrue(UpdatePolicy.isCheckDue(last, last + 5 * UpdatePolicy.CHECK_INTERVAL_MS, UpdatePolicy.CHECK_INTERVAL_MS))
    }

    @Test
    fun aTimestampInTheFutureIsDue() {
        // Clock skew (user changed the clock, NTP correction, restored backup) must not park the next
        // check arbitrarily far ahead - that would silently disable update checks for good.
        val now = 1_700_000_000_000L
        assertTrue(UpdatePolicy.isCheckDue(lastCheckAtMs = now + 1, nowMs = now, intervalMs = UpdatePolicy.CHECK_INTERVAL_MS))
        assertTrue(UpdatePolicy.isCheckDue(lastCheckAtMs = now + 365L * UpdatePolicy.CHECK_INTERVAL_MS, nowMs = now, intervalMs = UpdatePolicy.CHECK_INTERVAL_MS))
    }

    @Test
    fun theIntervalIsTwentyFourHours() {
        assertEquals(86_400_000L, UpdatePolicy.CHECK_INTERVAL_MS)
    }

    @Test
    fun theIntervalDefaultsToTwentyFourHours() {
        val last = 1_700_000_000_000L
        assertFalse(UpdatePolicy.isCheckDue(last, last + UpdatePolicy.CHECK_INTERVAL_MS - 1))
        assertTrue(UpdatePolicy.isCheckDue(last, last + UpdatePolicy.CHECK_INTERVAL_MS))
    }
}
