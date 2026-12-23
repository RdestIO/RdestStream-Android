package info.dvkr.screenstream.ui.preview

import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The grabber's full screen: its controls, their 3 s, and the window state it sets (landscape, no system bars, screen
 * on) and undoes. Compose and activity code no JVM test can run, so it is pinned in the source text, which shows the
 * code is still there, not that it runs.
 */
class UsbGrabberFullScreenContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val fullScreen = file("java/info/dvkr/screenstream/ui/preview/UsbGrabberFullScreenPreview.kt").readText()

    // The preview package, in whichever of its files the window state lives.
    private val preview = file("java/info/dvkr/screenstream/ui/preview").listFiles()!!.filter { it.extension == "kt" }.sortedBy { it.name }
        .joinToString("\n") { it.readText() }

    private fun assertIn(source: String, vararg fragments: String) = fragments.forEach { assertTrue(it in source, "Missing: $it") }

    @Test
    fun theControlsHideAfterThreeSecondsOnlyOverAPicture() {
        assertIn(fullScreen, "private val CONTROLS_TIMEOUT = 3.seconds", "visible = controlsVisible.value || showingPicture.not()")
        assertTrue(Regex("""if \(controlsVisible\.value && showingPicture\) \{\s*delay\(CONTROLS_TIMEOUT\)\s*controlsVisible\.value = false""") in fullScreen)
    }

    @Test
    fun aTapTogglesTheControlsAndAStreamStateChangeShowsThem() {
        assertIn(fullScreen, "controlsVisible.value = controlsVisible.value.not()")
        assertTrue(Regex("""LaunchedEffect\(streamState\.value\) \{\s*controlsVisible\.value = true""") in fullScreen)
    }

    @Test
    fun theControlsAreTheSame() = assertIn(
        fullScreen,
        "R.drawable.arrow_back_24px", "R.string.app_usb_grabber_preview_close",
        "R.string.app_usb_grabber_preview_format",
        "R.drawable.aspect_ratio_24px", "R.string.app_usb_grabber_preview_fit", "R.string.app_usb_grabber_preview_fill",
        "StreamControl(",
        "R.drawable.picture_in_picture_24px", "R.string.app_usb_grabber_window_short",
        "onFloatingWindow = if (PreviewWindowService.isSupported) showWindow else null",
        "BackHandler { viewModel.closeFullScreen() }"
    )

    @Test
    fun theFullScreenTurnsLandscapeHidesTheBarsKeepsTheScreenOnAndUndoesIt() {
        assertIn(fullScreen, "FullScreenWindow(viewModel)")
        assertIn(
            preview,
            ".orientationBeforeFullScreen == null)",
            ".orientationBeforeFullScreen = activity.requestedOrientation",
            "activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE",
            "insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE",
            "insetsController.hide(WindowInsetsCompat.Type.systemBars())",
            "window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)",
            "window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)",
            "if (activity.isChangingConfigurations) return@onDispose",
            "insetsController.show(WindowInsetsCompat.Type.systemBars())",
            "insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT",
            ".orientationBeforeFullScreen ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED",
            ".orientationBeforeFullScreen = null"
        )
    }

    // Without an address nothing can start: the hint comes at once, and recoverError() (which drops a cached consent and aborts a
    // recording start) is not sent.
    @Test
    fun withoutAPublishAddressStartShowsTheHintAndLeavesTheModuleAlone() {
        val onClick = fullScreen.substringAfter("private fun StreamControl(", "").substringBefore("enabled = starting.value.not()")
        val check = assertNotNull(Regex("""if \(module is RtspStreamingModule\) \{\s*module\.awaitSettingsLoaded\(\)\s*if \(module\.hasPublishAddress\(\)\.not\(\)\) \{""").find(onClick), onClick)
        val branch = onClick.substring(check.range.last).substringBefore("\n                            }\n")
        assertIn(branch, "startFailed.value = true", "return@launch")
        assertTrue("recoverError" !in branch, branch)
        listOf("module.recoverError()", "module.canStartStreamFromBackground()", "overlayAutoStart.request()").forEach {
            assertTrue(onClick.indexOf(it) > check.range.last, "$it comes after the address check")
        }
    }

    @Test
    fun theOrientationToRestoreSurvivesTheActivitysRecreation() = assertIn(
        preview,
        "KEY_ORIENTATION = \"usbGrabberPreviewOrientation\"",
        "get() = savedStateHandle[KEY_ORIENTATION]",
        "savedStateHandle[KEY_ORIENTATION] = value"
    )
}
