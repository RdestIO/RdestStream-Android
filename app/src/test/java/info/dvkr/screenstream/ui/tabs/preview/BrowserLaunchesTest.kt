package info.dvkr.screenstream.ui.tabs.preview

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserLaunchesTest {

    private val launches = BrowserLaunches().apply { shown() }
    private val loginUrl = "https://auth.example.com/oauth/v2/authorize?state=S1"

    private fun openLogin(): BrowserLaunch {
        assertTrue(launches.startLogin())
        launches.open(loginUrl, forLogin = true)
        return assertNotNull(launches.launch.value).also { assertEquals(loginUrl, it.url) }
    }

    @Test fun aSecondTapCannotStartAnotherLoginBeforeTheBrowserCoversTheTab() {
        val launch = openLogin()
        assertTrue(launches.loginStarting.value); assertFalse(launches.startLogin())
        launches.tried(launch, opened = true)
        assertNull(launches.launch.value); assertTrue(launches.loginStarting.value); assertFalse(launches.startLogin())
        launches.hidden()
        assertFalse(launches.loginStarting.value); assertTrue(launches.startLogin())
    }

    // m2: the tab left before the browser opened; on the next visit, maybe hours later, the browser must not open by itself.
    @Test fun aLoginAddressTheTabHasNotOpenedIsDroppedWhenItGoes() {
        openLogin()
        launches.hidden()
        assertNull(launches.launch.value); assertFalse(launches.loginStarting.value)
        launches.shown()
        assertNull(launches.launch.value); assertTrue(launches.startLogin())
    }

    @Test fun aLoginAddressThatArrivesWhileTheTabIsHiddenIsDropped() {
        assertTrue(launches.startLogin())
        launches.hidden()
        launches.open(loginUrl, forLogin = true)
        assertNull(launches.launch.value); assertFalse(launches.loginStarting.value); assertFalse(launches.noBrowser.value)
        launches.shown()
        assertNull(launches.launch.value); assertTrue(launches.startLogin())
    }

    @Test fun aLogoutAddressWaitsForTheTabThatOpensIt() {
        launches.hidden()
        launches.open("https://auth.example.com/oidc/v1/end_session?state=S2", forLogin = false)
        launches.shown()
        assertEquals(false, launches.launch.value?.forLogin)
    }

    @Test fun aDeviceWithoutABrowserEndsTheAttemptWithAMessageTheNextTapClears() {
        launches.tried(openLogin(), opened = false)
        assertTrue(launches.noBrowser.value); assertFalse(launches.loginStarting.value); assertNull(launches.launch.value)
        assertTrue(launches.startLogin()); assertFalse(launches.noBrowser.value)
    }

    @Test fun aStartThatEndsBeforeTheBrowserFreesTheButton() {
        assertTrue(launches.startLogin())
        launches.loginEnded()
        assertFalse(launches.loginStarting.value); assertTrue(launches.startLogin())
    }

    @Test fun aLogoutWithoutABrowserShowsNoMessage() {
        launches.open("https://auth.example.com/oidc/v1/end_session?state=S2", forLogin = false)
        launches.tried(assertNotNull(launches.launch.value), opened = false)
        assertFalse(launches.noBrowser.value); assertFalse(launches.loginStarting.value); assertNull(launches.launch.value)
    }

    @Test fun anAnswerForAnAddressNoLongerWaitingIsIgnored() {
        val first = openLogin()
        launches.tried(first, opened = true)
        launches.hidden()
        launches.shown()
        val second = openLogin()
        launches.tried(first, opened = false)
        assertEquals(second, launches.launch.value); assertFalse(launches.noBrowser.value); assertTrue(launches.loginStarting.value)
    }

    @Test fun theAddressIsNotInTheLaunchsText() = assertFalse(BrowserLaunch(loginUrl, forLogin = true).toString().contains("S1"))
}
