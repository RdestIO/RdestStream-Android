package info.dvkr.screenstream.ui.preview

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * At most one full screen: the grabber's or the stream preview's. [FullScreens] runs here on a fake activity window; the composable
 * around it ([FullScreenWindow]) is pinned in the source text.
 */
class FullScreensTest {

    private companion object {
        const val UNSPECIFIED = -1
        const val PORTRAIT = 1
        const val SENSOR_LANDSCAPE = 6
    }

    private class Window(override var requestedOrientation: Int = PORTRAIT) : FullScreenActivity {
        val calls = mutableListOf<String>()
        var barsHidden = false
        var screenOn = false

        override fun hideBarsAndKeepScreenOn() {
            calls += "hide bars, screen on"
            barsHidden = true
            screenOn = true
        }

        override fun showBarsAndLetScreenOff() {
            calls += "show bars, screen off"
            barsHidden = false
            screenOn = false
        }
    }

    private class Screen : FullScreenOrientation {
        override var orientationBeforeFullScreen: Int? = null
        var left = 0
    }

    private val fullScreens = FullScreens()
    private val window = Window()
    private val grabber = Screen()
    private val stream = Screen()

    private fun open(screen: Screen, on: Window = window) = fullScreens.open(screen, on) { screen.left++ }

    private fun assertGivenBack(on: Window = window) {
        assertEquals(PORTRAIT, on.requestedOrientation)
        assertFalse(on.barsHidden)
        assertFalse(on.screenOn)
    }

    private fun assertFullScreen(on: Window = window) {
        assertEquals(SENSOR_LANDSCAPE, on.requestedOrientation)
        assertTrue(on.barsHidden)
        assertTrue(on.screenOn)
    }

    // The grabber's full screen alone, as before: the same window changes in the same order, undone once.
    @Test fun oneFullScreenAloneSetsTheWindowAndGivesItBack() {
        open(grabber)
        assertFullScreen()
        assertEquals(PORTRAIT, grabber.orientationBeforeFullScreen)

        fullScreens.close(grabber, window)
        assertGivenBack()
        assertNull(grabber.orientationBeforeFullScreen)
        assertEquals(listOf("hide bars, screen on", "show bars, screen off"), window.calls)
        assertEquals(0, grabber.left)
    }

    @Test fun openingOneReplacesTheOtherInEitherOrder() {
        listOf(grabber to stream, stream to grabber).forEach { (first, second) ->
            open(first)
            open(second)
            assertEquals(1, first.left)
            assertEquals(0, second.left)
            assertFullScreen()
            assertEquals(PORTRAIT, second.orientationBeforeFullScreen)
            assertNull(first.orientationBeforeFullScreen)

            // The replaced one goes, after the other took over: nothing of the window changes.
            fullScreens.close(first, window)
            assertFullScreen()

            fullScreens.close(second, window)
            assertGivenBack()
            assertEquals(1, window.calls.count { it == "show bars, screen off" })
            assertEquals(1, first.left)

            first.left = 0
            window.calls.clear()
        }
    }

    @Test fun eachFullScreenOpenedAfterTheOtherClosedGivesTheWindowBack() {
        open(grabber)
        fullScreens.close(grabber, window)
        open(stream)
        assertFullScreen()
        assertEquals(PORTRAIT, stream.orientationBeforeFullScreen)
        fullScreens.close(stream, window)
        assertGivenBack()
        assertEquals(0, grabber.left + stream.left)
    }

    @Test fun aThirdOpenReplacesTheSecondAndStillGoesBackToTheFirstOrientation() {
        open(grabber)
        open(stream)
        open(grabber)
        assertEquals(1, grabber.left)
        assertEquals(1, stream.left)
        assertEquals(PORTRAIT, grabber.orientationBeforeFullScreen)
        fullScreens.close(stream, window)
        assertFullScreen()
        fullScreens.close(grabber, window)
        assertGivenBack()
    }

    // The recreated activity asks for landscape already; the full screen opens on it again.
    @Test fun aRecreationKeepsWhereToGoBackAndDropsWhatTheOldCompositionGave() {
        open(stream)
        fullScreens.recreated(stream)
        assertEquals(PORTRAIT, stream.orientationBeforeFullScreen)

        val recreated = Window(requestedOrientation = SENSOR_LANDSCAPE)
        open(stream, recreated)
        assertEquals(0, stream.left)
        assertEquals(PORTRAIT, stream.orientationBeforeFullScreen)
        assertFullScreen(recreated)

        fullScreens.close(stream, recreated)
        assertGivenBack(recreated)
    }

    @Test fun aFullScreenGoneWithItsCompositionIsNotToldToLeave() {
        open(grabber)
        fullScreens.recreated(grabber)
        open(stream)
        assertEquals(0, grabber.left)
    }

    // The stream's full screen was left with Home, its preview ended while the app was away, and the activity was relaunched for a
    // configuration change: nothing opens again, and the window still goes back to how it was before the full screen, once.
    @Test fun aFullScreenThatEndedWhileItsActivityWasAwayGivesTheWindowBackAfterTheRelaunch() {
        open(stream)
        fullScreens.recreated(stream)

        val relaunched = Window(requestedOrientation = SENSOR_LANDSCAPE).apply { hideBarsAndKeepScreenOn() }
        fullScreens.settle(relaunched)
        assertGivenBack(relaunched)
        assertNull(stream.orientationBeforeFullScreen)

        fullScreens.settle(relaunched)
        fullScreens.close(stream, relaunched)
        assertEquals(1, relaunched.calls.count { it == "show bars, screen off" })
        assertEquals(0, stream.left)
    }

    @Test fun aFullScreenOpenAgainAfterTheRelaunchKeepsTheWindowUntilItCloses() {
        open(grabber)
        fullScreens.recreated(grabber)
        val relaunched = Window(requestedOrientation = SENSOR_LANDSCAPE)
        open(grabber, relaunched)
        fullScreens.settle(relaunched)
        assertFullScreen(relaunched)

        fullScreens.close(grabber, relaunched)
        assertGivenBack(relaunched)
        assertEquals(1, relaunched.calls.count { it == "show bars, screen off" })
    }

    // The other full screen opens in the relaunched activity instead: it goes back to the orientation from before the first.
    @Test fun anotherFullScreenOpenedAfterTheRelaunchTakesItsPlace() {
        open(stream)
        fullScreens.recreated(stream)
        val relaunched = Window(requestedOrientation = SENSOR_LANDSCAPE)
        open(grabber, relaunched)
        fullScreens.settle(relaunched)

        assertEquals(PORTRAIT, grabber.orientationBeforeFullScreen)
        assertNull(stream.orientationBeforeFullScreen)
        assertEquals(0, stream.left)
        assertFullScreen(relaunched)
        fullScreens.close(grabber, relaunched)
        assertGivenBack(relaunched)
    }

    // A process that ended under a full screen leaves the activity asking for landscape, and nothing in memory to go back to.
    @Test fun aLandscapeLeftByAnEndedProcessGoesWhenNoFullScreenOpens() {
        val restored = Window(requestedOrientation = SENSOR_LANDSCAPE)
        fullScreens.settle(restored)
        assertEquals(UNSPECIFIED, restored.requestedOrientation)
        assertFalse(restored.barsHidden)
        assertFalse(restored.screenOn)
    }

    // The grabber keeps its orientation to go back to in the activity's saved state, and its full screen opens again.
    @Test fun aFullScreenOpenAgainAfterTheProcessEndedKeepsItsWindow() {
        grabber.orientationBeforeFullScreen = PORTRAIT
        val restored = Window(requestedOrientation = SENSOR_LANDSCAPE)
        open(grabber, restored)
        fullScreens.settle(restored)
        assertFullScreen(restored)
        fullScreens.close(grabber, restored)
        assertGivenBack(restored)
    }

    @Test fun settlingWithNothingToGiveBackChangesNothing() {
        fullScreens.settle(window)
        open(stream)
        fullScreens.close(stream, window)
        window.calls.clear()
        fullScreens.settle(window)
        assertEquals(emptyList<String>(), window.calls)
        assertEquals(PORTRAIT, window.requestedOrientation)
    }

    @Test fun aCloseOfAFullScreenThatIsNotOpenChangesNothing() {
        fullScreens.close(grabber, window)
        assertEquals(emptyList<String>(), window.calls)
        assertEquals(PORTRAIT, window.requestedOrientation)
    }

    // What the stream window opened over a full screen waits for: a replacement or a recreation leaves one open.
    @Test fun oneIsOpenFromTheFirstOpenToTheLastClose() {
        assertFalse(fullScreens.anyOpen.value)
        open(stream)
        assertTrue(fullScreens.anyOpen.value)
        open(grabber)
        fullScreens.close(stream, window)
        assertTrue(fullScreens.anyOpen.value)

        fullScreens.recreated(grabber)
        assertTrue(fullScreens.anyOpen.value)
        val relaunched = Window(requestedOrientation = SENSOR_LANDSCAPE)
        open(grabber, relaunched)
        fullScreens.settle(relaunched)
        assertTrue(fullScreens.anyOpen.value)

        fullScreens.close(grabber, relaunched)
        assertFalse(fullScreens.anyOpen.value)
    }

    @Test fun oneLeftBehindByARecreationIsClosedWhenTheRelaunchedActivitySettles() {
        open(grabber)
        fullScreens.recreated(grabber)
        assertTrue(fullScreens.anyOpen.value)
        fullScreens.settle(Window(requestedOrientation = SENSOR_LANDSCAPE))
        assertFalse(fullScreens.anyOpen.value)
    }

    @Test fun theComposableLeavesTheWindowToTheHolder() {
        fun source(path: String) = listOf("src/main/", "app/src/main/").map { File(it + path) }.first { it.exists() }
        val fullScreenWindow = source("java/info/dvkr/screenstream/ui/preview/FullScreenWindow.kt").readText()
        val composable = fullScreenWindow.substringAfter("internal fun FullScreenWindow(").substringBefore("private class ActivityWindow")
        listOf(
            "fullScreens.open(orientation, window) { currentLeaveForAnother.value.invoke() }",
            "if (activity.isChangingConfigurations) return@onDispose fullScreens.recreated(orientation)",
            "fullScreens.close(orientation, window)"
        ).forEach { assertTrue(it in composable, it) }
        listOf("requestedOrientation", "FLAG_KEEP_SCREEN_ON", "insetsController").forEach { assertFalse(it in composable, it) }

        // Nothing else in the app keeps the screen on by the window or sets the orientation. The system bars are hidden by the full screens
        // and by the grid on a phone in landscape (spec 10.3; dated exception to the protection of this test, 2026-12-15): matched on the
        // operation, whatever the controller's name.
        fun writers(operation: Regex) = source("java/info/dvkr/screenstream").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { operation in it.readText() }.map { it.name }.sorted().toList()
        assertEquals(listOf("FullScreenWindow.kt"), writers(Regex("""FLAG_KEEP_SCREEN_ON|requestedOrientation =""")))
        val barsHidden = Regex("""\.hide\([^)]*\b(systemBars|statusBars|navigationBars)\(""")
        assertEquals(listOf("FullScreenWindow.kt", "GridSystemBars.kt"), writers(barsHidden))

        assertTrue("FullScreenWindow(viewModel) {" in source("java/info/dvkr/screenstream/ui/preview/UsbGrabberFullScreenPreview.kt").readText())

        // The holder settles after both hosts: effects run in composition order, so it sees whether either opened again.
        val content = source("java/info/dvkr/screenstream/ui/ScreenStreamContent.kt").readText()
        val hosts = content.indexOf("StreamFullScreenHost(modifier")
        assertTrue(content.indexOf("UsbGrabberFullScreenPreviewHost(modifier") in 0 until hosts)
        assertTrue(content.indexOf("FullScreensSettled()") > hosts)
        assertTrue("fullScreens.settle(ActivityWindow(" in fullScreenWindow)

        // A new activity composes both full screens in its first frame: the one the user asked for wins.
        val activity = source("java/info/dvkr/screenstream/SingleActivity.kt").readText()
        val grabberExtra = activity.substringAfter("private fun consumeOpenUsbGrabberPreviewExtra").substringBefore("private fun consumeOpenRecordingsExtra")
        assertTrue(
            grabberExtra.indexOf("if (firstFrame && streamPreviewController.fullScreen.value) streamPreviewController.leaveFullScreenForAnother(this)")
                in 0 until grabberExtra.indexOf("usbGrabberPreviewViewModel.openFullScreen()")
        )
        val streamExtra = activity.substringAfter("private fun consumeOpenStreamPreviewExtra").substringBefore("private fun startOverlayServiceIfNeeded")
        assertTrue(
            streamExtra.indexOf("if (firstFrame && usbGrabberPreviewViewModel.fullScreen.value) usbGrabberPreviewViewModel.leaveFullScreenForAnother(this)")
                in 0 until streamExtra.indexOf("streamPreviewController.showFullScreen()")
        )
        assertTrue("consumeOpenUsbGrabberPreviewExtra(intent, firstFrame = true)" in activity)
        assertTrue("consumeOpenStreamPreviewExtra(intent, firstFrame = true)" in activity)
        assertTrue("consumeOpenUsbGrabberPreviewExtra(intent, firstFrame = false)" in activity)
        assertTrue("consumeOpenStreamPreviewExtra(intent, firstFrame = false)" in activity)
        assertTrue("FullScreenWindow(controller) {" in source("java/info/dvkr/screenstream/ui/viewer/StreamFullScreen.kt").readText())
    }
}
