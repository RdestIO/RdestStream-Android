package info.dvkr.screenstream.viewer

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The preview's service, full screen and their place in the app, which no JVM test can run. Pinned in the source text: it shows the
 * code is there, not that it runs.
 */
class StreamPreviewContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private fun sources(dir: String): Map<String, String> =
        file(dir).walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.path to it.readText() }

    private val preview = sources("java/info/dvkr/screenstream/viewer") + sources("java/info/dvkr/screenstream/ui/viewer")
    private val app = sources("java/info/dvkr/screenstream")
    private val service = file("java/info/dvkr/screenstream/viewer/StreamPreviewService.kt").readText()
    private val fullScreen = file("java/info/dvkr/screenstream/ui/viewer/StreamFullScreen.kt").readText()
    private val exit = file("java/info/dvkr/screenstream/ui/tabs/exit/ExitTabContent.kt").readText()

    private fun assertIn(source: String, vararg fragments: String) = fragments.forEach { assertTrue(it in source, "Missing: $it") }

    // Broadcast guard: the preview reaches neither the streaming modules, the recording, a wake lock nor another service of the app.
    @Test fun thePreviewTouchesNoStreamingAndNoOtherService() {
        val forbidden = listOf(
            "StreamingModule", "stopStream", "stopModule", "RecordingController", "WakeLock", "PowerManager", "NotificationHelper",
            "OverlayService", "PreviewWindowService", "stopService(", "bindService(", "START_STICKY", "START_REDELIVER_INTENT",
            "info.dvkr.screenstream.webrtc", "info.dvkr.screenstream.rtsp", "info.dvkr.screenstream.recording"
        )
        val names = preview.keys.map { File(it).name }
        listOf("StreamPreviewController.kt", "StreamPreviewService.kt", "PreviewLook.kt", "PreviewMachine.kt", "StreamFullScreen.kt", "StreamPreviewWindowView.kt")
            .forEach { assertTrue(it in names, "$it not among $names") }
        preview.forEach { (path, text) -> forbidden.forEach { assertFalse(it in text, "$path: $it") } }
    }

    @Test fun onlyTheControllersHostStartsTheService() {
        val starts = app.filterValues { "StreamPreviewService.start(" in it }.keys.map { File(it).name }
        assertEquals(listOf("StreamPreviewService.kt"), starts)
        assertIn(service, "override fun start() = StreamPreviewService.start(context)", "ContextCompat.startForegroundService(")
        val hosts = app.filterValues { "StreamPreviewService.Host(" in it }.keys.map { File(it).name }
        assertEquals(listOf("AppKoinModule.kt"), hosts)
    }

    // A service started with startForegroundService and stopped before startForeground takes the process down, the app's stream with it.
    // The handshake's decisions are StreamPreviewServiceStop's, run in StreamPreviewServiceStopTest; here, that the service follows them.
    @Test fun theServiceGoesForegroundBeforeItCanStopAndStopsOnlyItself() {
        val onCreate = service.substringAfter("override fun onCreate()").substringBefore("override fun onStartCommand")
        assertTrue(onCreate.indexOf("goForeground()") in 0 until onCreate.indexOf("stopSelf"))
        val stopIfEnded = body(service, "private fun stopIfEnded", "private fun showWindow")
        assertTrue(Regex("""stop\.stopIfEnded\(\s*ended\s*\)\s*\{\s*startId\s*->\s*stopSelfResult\(startId\)""") in stopIfEnded)
        assertEquals(1, Regex("""stopSelfResult\(""").findAll(service).count())
        val goForeground = body(service, "private fun goForeground()", "private fun updateNotification")
        assertTrue(goForeground.indexOf("ServiceCompat.startForeground(") in 0 until goForeground.indexOf("stop.wentForeground()"))
        assertIn(body(service, "override fun onStartCommand", "override fun onConfigurationChanged"), "stop.started(startId)")
        assertIn(
            service,
            "return START_NOT_STICKY", "NOTIFICATION_ID = 402", "ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0",
            "\"info.dvkr.screenstream.NOTIFICATION_CHANNEL_STREAM_PREVIEW\"", "NotificationManager.IMPORTANCE_MIN",
            "if (stop.closesPreviewOnDestroy) controller.close()", "if (intent?.action == ACTION_CLOSE) controller.close()",
            "R.string.app_preview_notification_title, name", "R.string.app_preview_close", "SingleActivity.EXTRA_OPEN_STREAM_PREVIEW, true"
        )
    }

    // FLAG_KEEP_SCREEN_ON is a window flag: it holds only while the full screen is in front. Leaving the app does not end the preview.
    @Test fun onlyCloseAndBackEndThePreviewFromTheFullScreen() {
        assertIn(
            fullScreen,
            "FullScreenWindow(controller)", "BackHandler { controller.close() }", "onClose = controller::close", "controller.attachSurface(holder.surface)"
        )
        assertTrue(Regex("""override fun surfaceDestroyed\(holder: SurfaceHolder\)\s*(=|\{)\s*controller\.detachSurface\(holder\.surface\)""") in fullScreen)
        assertEquals(2, Regex("""controller(::|\.)close\b""").findAll(fullScreen).count())
        listOf("LifecycleEventEffect", "LifecycleResumeEffect", "LifecycleEventObserver", "ON_STOP", "ON_PAUSE", "onPause", "onStop", "WakeLock")
            .forEach { assertFalse(it in fullScreen, it) }
    }

    @Test fun exitStopsTheModuleAsBeforeAndThePreviewApart() =
        assertIn(exit, "streamingModulesManager.stopModule()", "PreviewWindowService.close(this)", "streamPreviewController.close()")

    private val window = file("java/info/dvkr/screenstream/viewer/StreamPreviewWindowView.kt").readText()
    private fun body(source: String, start: String, end: String): String = source.substringAfter(start).substringBefore(end)

    // Below Android 8 there is no window and no button; without the permission the button asks for it and the service shows nothing.
    @Test fun theWindowNeedsAndroid8AndTheOverlayPermission() {
        assertIn(service, "internal val isWindowSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O")
        assertIn(
            body(service, "private fun showWindow()", "private fun addWindow()"),
            "if (isWindowSupported.not() || Settings.canDrawOverlays(this).not())",
            "if (StreamPreviewWindowRules.opens(controller.ui.value, controller.fullScreen.value)) addWindow()"
        )
        assertIn(
            fullScreen,
            "controller.moveToWindow { StreamPreviewService.showWindow(requestContext) }",
            "onWindow = if (StreamPreviewService.isWindowSupported && ui.phase !is PreviewPhase.Closed) showWindow else null",
            "R.string.app_preview_window"
        )
    }

    // The 2 s check runs only while a window shows: without one the preview needs no overlay permission.
    @Test fun theWindowFollowsThePreviewAndARevokedPermissionClosesBoth() {
        val addWindow = body(service, "private fun addWindow()", "private fun removeWindow()")
        assertIn(
            addWindow,
            "combine(controller.ui, controller.fullScreen, controller.failedSurfaces, controller.drawnSurfaces)",
            "if (ui != null && StreamPreviewWindowRules.stays(ui, fullScreen, expanding = expanding?.isActive == true))",
            "drawn = surface?.let { it in drawn } == true",
            "delay(PERMISSION_CHECK_INTERVAL)",
            "if (Settings.canDrawOverlays(this@StreamPreviewService).not())"
        )
        assertTrue(Regex("""else \{\s*removeWindow\(\)\s*stopIfEnded\("WindowGone"\)""") in addWindow)
        assertTrue(Regex("""revoked\. Closing the preview\."\)\)\s*removeWindow\(\)\s*controller\.close\(\)""") in addWindow)
        assertEquals(1, Regex("""PERMISSION_CHECK_INTERVAL\)""").findAll(service).count())
        assertIn(service, "PERMISSION_CHECK_INTERVAL = 2.seconds", "StreamPreviewWindowRules.serviceEnds(controller.ui.value, windowShown = windowView != null)")
        assertIn(body(service, "override fun onDestroy()", "private fun stopIfEnded"), "removeWindow()")
    }

    // "Full screen" brings the activity first, while the window still shows; the window goes once the full screen has a surface of its own
    // (m8: a blocked background start does not throw), and stays when none comes. The player is the controller's throughout.
    @Test fun theWindowsButtonsOnlyAskTheController() {
        val expand = body(service, "private fun expand()", "private fun toggleSound()")
        assertIn(expand, ".putExtra(SingleActivity.EXTRA_OPEN_STREAM_PREVIEW, true)", "controller.showFullScreen()", "scope.launch(Dispatchers.Main)")
        assertTrue(expand.indexOf("startActivity(intent)") in 0 until expand.indexOf("expanding = "))
        assertTrue(expand.indexOf("expanding = ") in 0 until expand.indexOf("controller.showFullScreen()"))
        val wait = "if (controller.awaitFullScreenSurface(before, { windowListener?.surface }, FULL_SCREEN_WAIT)) {"
        assertIn(expand, wait)
        val waited = body(expand, wait, "\n        }\n")
        assertIn(waited.substringBefore("} else {"), "removeWindow()", "stopIfEnded(\"FullScreen\")")
        assertIn(waited.substringAfter("} else {"), "controller.leaveFullScreen()")
        assertEquals(1, Regex("""removeWindow\(\)""").findAll(expand).count())
        assertIn(service, "private val FULL_SCREEN_WAIT = 3.seconds")
        assertIn(body(service, "private fun removeWindow()", "private fun expand()"), "expanding?.cancel()")
        val listener = body(service, "private inner class WindowListener", "private inline fun guarded")
        assertIn(
            listener,
            "controller.attachSurface(surface)", "controller.detachSurface(surface)", "guarded(\"onSound\") { toggleSound() }",
            "guarded(\"onFullScreen\") { expand() }", "controller.close()", "guarded(\"onPlaced\") { savePlace(place) }"
        )
        assertEquals(6, Regex("""override fun """).findAll(listener).count())
        assertEquals(6, Regex("""override fun \w+\([^)]*\) = guarded\(""").findAll(listener).count())
        assertIn(window, "R.drawable.volume_off_24px, SoundButton.UNAVAILABLE.description, Gravity.BOTTOM or Gravity.START", "setPicturePresent(look.autoHideControls)")
        assertTrue(Regex("""StreamPreviewWindowRules\.controlsComeBack\(previous\.look, look\)\s*if \(controlsBack\) setPicturePresent""") in window)
    }

    // The grabber's window keeps its keys; neither window reads or writes the other's.
    @Test fun theWindowKeepsItsPlaceUnderItsOwnKeys() {
        assertIn(
            service,
            "savedPlace = StreamPreviewWindowPlacement.savedPlace(settings)",
            "appSettings.updateData { StreamPreviewWindowPlacement.withPlace(this, place) }"
        )
        preview.forEach { (path, text) -> listOf("usbGrabberWindow", "USB_GRABBER_WINDOW").forEach { assertFalse(it in text, "$path: $it") } }
        val grabberService = file("java/info/dvkr/screenstream/overlay/PreviewWindowService.kt").readText()
        listOf("streamPreviewWindow", "STREAM_PREVIEW_WINDOW").forEach { assertFalse(it in grabberService, it) }
    }

    // Built over the landscape full screen, the window takes every bounds from the place the user left it at, in the area they left it
    // in (FloatingWindowPlacementTest), and saves that place with its area.
    @Test fun theWindowTakesEveryBoundsFromItsPlace() {
        val frame = file("java/info/dvkr/screenstream/overlay/FloatingWindowFrame.kt").readText()
        assertIn(window, "savedPlace = savedPlace")
        assertIn(frame, "private val placement = FloatingWindowPlacement(savedPlace)", "frameListener.onPlaced(placement.placed(geometry, end.bounds))")
        // Built, a new picture shape, a new area, a new corner for a window never placed.
        assertEquals(4, Regex("""bounds: FloatingWindowBounds = placedBounds\(\)|applyBounds\(placedBounds\(\)\)""").findAll(frame).count())
    }

    // The window takes the picture's shape from its first render, which comes before addView copies its layout.
    @Test fun theWindowIsShapedBeforeItIsAdded() {
        val addWindow = body(service, "private fun addWindow()", "private fun removeWindow()")
        val render = addWindow.indexOf("view.render(PreviewLook.of(ui)")
        assertTrue(render in 0 until addWindow.indexOf("wm.addView(view, view.windowLayoutParams)"))
    }

    // A window that cannot be added, and a "Full screen" whose activity cannot start, leave no preview without a host.
    @Test fun aFailedHandOverClosesThePreviewAsUnavailable() {
        val addWindow = body(service, "private fun addWindow()", "private fun removeWindow()")
        assertEquals(3, Regex("""\?: return controller\.closeUnavailable\(\)""").findAll(addWindow).count())
        val expand = body(service, "private fun expand()", "private fun toggleSound()")
        assertTrue(expand.indexOf("if (started.not()) return controller.closeUnavailable()") in 0 until expand.indexOf("controller.showFullScreen()"))
    }

    // Disabled for TalkBack too; its touch still ends the press like any control's.
    @Test fun theWindowsSoundButtonIsDisabledForAccessibility() {
        assertIn(window, "info.isEnabled = soundEnabled", "AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK")
        assertFalse("sound.isEnabled" in window)
    }

    // The words come from one mapping in PreviewLook.kt, for both hosts.
    @Test fun neitherHostMapsTheWordsItself() {
        val words = listOf(
            "app_preview_no_access", "app_preview_stream_gone", "app_preview_no_decoder", "app_preview_codec_unsupported", "app_preview_overloaded",
            "app_preview_unsupported_address", "app_preview_connecting", "app_preview_stream_stopped", "app_preview_sound_on", "app_preview_sound_off",
            "app_preview_no_sound"
        )
        listOf(window, fullScreen).forEach { source -> words.forEach { assertFalse("R.string.$it" in source, it) } }
    }

    // A preview never plays on with no host: the full screen replaced with no window to go to, or a window that cannot be shown. The
    // decisions are run in StreamPreviewControllerTest; here, that the app's calls reach them with the window's real start.
    @Test fun aPreviewThatCannotGetAnotherHostCloses() {
        assertIn(
            service,
            "leaveFullScreenForAnother(StreamPreviewService.isWindowSupported && Settings.canDrawOverlays(context)) { StreamPreviewService.showWindowOverFullScreen(context) }",
            "internal fun showWindow(context: Context): Boolean ="
        )
        assertIn(body(service, "internal fun showWindow(context: Context): Boolean =", "\n    }"), "setAction(ACTION_SHOW_WINDOW)", ".isSuccess")
        val showWindow = body(service, "private fun showWindow()", "private fun addWindow()")
        assertIn(showWindow, "if (controller.fullScreen.value.not()) controller.close()")
    }

    // The window the grabber's full screen sends the preview to opens, never placed, where that screen has no controls; "Window" on the
    // stream's own full screen keeps the usual corner.
    @Test fun theGrabbersFullScreenTakingOverOpensTheWindowOverIt() {
        assertIn(
            body(service, "internal fun showWindowOverFullScreen(context: Context): Boolean =", "\n    }"),
            "setAction(ACTION_SHOW_WINDOW)", "putExtra(EXTRA_OVER_FULL_SCREEN, true)", ".isSuccess"
        )
        assertIn(
            body(service, "override fun onStartCommand", "override fun onConfigurationChanged"),
            "windowCorner.windowAsked(intent.getBooleanExtra(EXTRA_OVER_FULL_SCREEN, false))"
        )
        assertIn(body(service, "private fun addWindow()", "private fun removeWindow()"), "initialCorner = windowCorner.corner")
        assertIn(window, "initialCorner = initialCorner")
        assertFalse("showWindowOverFullScreen" in fullScreen)
        assertIn(service, "internal fun showWindow(context: Context): Boolean =")
    }

    // Once no full screen is open in the app, that window takes the usual corner, unless the user placed it (StreamPreviewWindowPlacementTest).
    @Test fun theWindowOpenedOverAFullScreenFollowsTheFullScreensClosing() {
        assertIn(
            body(service, "override fun onCreate()", "override fun onStartCommand"),
            "fullScreenOpen.collect { open -> if (windowCorner.fullScreenOpen(open)) windowView?.setInitialCorner(windowCorner.corner) }"
        )
        assertIn(file("java/info/dvkr/screenstream/ui/preview/FullScreenWindow.kt").readText(), "internal val fullScreenOpen: StateFlow<Boolean> = fullScreens.anyOpen")
        assertIn(file("java/info/dvkr/screenstream/overlay/FloatingWindowFrame.kt").readText(), "internal fun setInitialCorner(corner: FloatingWindowCorner)")
        // The grabber's window keeps its corner.
        assertFalse("setInitialCorner" in file("java/info/dvkr/screenstream/overlay/PreviewWindowService.kt").readText())
    }

    // m6: the window's cover follows the frames drawn to the window's own surface, which the controller reports per surface.
    @Test fun theWindowsCoverFollowsTheFramesDrawnToItsSurface() {
        assertIn(window, "cover.visibility = if (StreamPreviewWindowRules.covered(current.look, current.drawn, current.surfaceFailed)) VISIBLE else GONE")
        assertFalse("playedHere" in window)
    }

    // m4: one pill for both full screens, the grabber's as it was.
    @Test fun bothFullScreensShareOneControlPill() {
        assertEquals(listOf("ControlPill.kt"), app.filterValues { Regex("""fun ControlPill\(""") in it }.keys.map { File(it).name })
        val grabber = file("java/info/dvkr/screenstream/ui/preview/UsbGrabberFullScreenPreview.kt").readText()
        listOf(fullScreen, grabber).forEach { assertTrue("ControlPill(onClick = " in it) }
    }

    @Test fun theWindowLeavesTheScreenTimeoutAlone() =
        listOf(service, window).forEach { source -> listOf("KEEP_SCREEN_ON", "keepScreenOn", "WakeLock").forEach { assertFalse(it in source, it) } }
}
