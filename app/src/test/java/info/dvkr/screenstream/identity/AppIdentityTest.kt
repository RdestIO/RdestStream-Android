package info.dvkr.screenstream.identity

import info.dvkr.screenstream.identity.AppHeaderNames.ANDROID_RELEASE
import info.dvkr.screenstream.identity.AppHeaderNames.ANDROID_SDK
import info.dvkr.screenstream.identity.AppHeaderNames.APP_VERSION
import info.dvkr.screenstream.identity.AppHeaderNames.APP_VERSION_CODE
import info.dvkr.screenstream.identity.AppHeaderNames.DEVICE_MODEL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AppIdentityTest {

    private fun identity(manufacturer: String? = "Bullitt", model: String? = "S62 Pro", release: String? = "11",
                         versionName: String = "1.11.0", versionCode: Int = 41, sdkInt: Int = 30) =
        AppIdentity(versionName, versionCode, sdkInt, release, manufacturer, model)
    private fun AppIdentity.value(name: String): String? = headers().toMap()[name]

    @Test fun aTypicalPhone() = assertEquals(
        listOf(APP_VERSION to "1.11.0", APP_VERSION_CODE to "41", ANDROID_SDK to "30", ANDROID_RELEASE to "11", DEVICE_MODEL to "Bullitt S62 Pro"),
        identity().headers())
    @Test fun theManufacturerIsNotRepeated() {
        assertEquals("samsung SM-G991B", identity("samsung", "SM-G991B").value(DEVICE_MODEL))
        assertEquals("HTC One", identity("HTC", "HTC One").value(DEVICE_MODEL))
        assertEquals("Motorola Edge", identity("motorola", "Motorola Edge").value(DEVICE_MODEL))
    }
    @Test fun aMissingPartLeavesTheOther() {
        assertEquals("S62 Pro", identity(null, "S62 Pro").value(DEVICE_MODEL)); assertEquals("Bullitt", identity("Bullitt", " ").value(DEVICE_MODEL))
        assertNull(identity(" ", null).value(DEVICE_MODEL)); assertNull(identity(release = "\u0000").value(ANDROID_RELEASE))
    }
    @Test fun controlCharactersAreRemovedAndTheValueTrimmed() {
        assertEquals("Bullitt S62 Pro", identity("\u0000 Bullitt\t", "S62\u0007 Pro\r\n").value(DEVICE_MODEL))
        assertEquals("S62 Pro", identity(null, "S62\u0085 Pro").value(DEVICE_MODEL))
    }
    @Test fun theModelIsCutAt64CharactersAndTrimmedAgain() {
        assertEquals("M".repeat(64), identity(null, "M".repeat(100)).value(DEVICE_MODEL))
        assertEquals("A".repeat(63), identity(null, "A".repeat(63) + " B").value(DEVICE_MODEL))
    }
    @Test fun theCutNeverSplitsACharacter() = assertEquals("%F0%9F%93%B1".repeat(64), identity(null, "📱".repeat(70)).value(DEVICE_MODEL))
    @Test fun nonAsciiAndPercentArePercentEncodedUtf8() {
        assertEquals("%E5%8D%8E%E4%B8%BA P30", identity("华为", "P30").value(DEVICE_MODEL))
        assertEquals("Moto g%C3%BC", identity(null, "Moto gü").value(DEVICE_MODEL))
        assertEquals("100%25 Phone", identity(null, "100% Phone").value(DEVICE_MODEL))
        assertEquals("Galaxy S10+ \"5G\"", identity(null, "Galaxy S10+ \"5G\"").value(DEVICE_MODEL))
    }
    @Test fun theReleaseIsCutAt16Characters() = assertEquals("11 (custom build", identity(release = "11 (custom build 2026)").value(ANDROID_RELEASE))
    @Test fun aVersionNameOutsideTheServerRuleIsLeftOut() {
        assertNull(identity(versionName = "1.11.0 beta").value(APP_VERSION)); assertNull(identity(versionName = "1".repeat(33)).value(APP_VERSION))
        assertEquals("1.11.0-rc.1+5", identity(versionName = "1.11.0-rc.1+5").value(APP_VERSION))
    }
    @Test fun numbersOutOfTheServerRangeAreLeftOut() {
        assertNull(identity(versionCode = 0).value(APP_VERSION_CODE))
        assertNull(identity(sdkInt = 0).value(ANDROID_SDK)); assertNull(identity(sdkInt = 1000).value(ANDROID_SDK))
    }
}
