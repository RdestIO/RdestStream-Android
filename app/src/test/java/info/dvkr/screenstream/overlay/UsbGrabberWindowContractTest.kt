package info.dvkr.screenstream.overlay

import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.common.settings.AppSettings
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The grabber window's service, settings and Android glue, which no JVM test can run. The settings keys, the hand-over
 * extra and the manifest are read directly; the rest is pinned in the source text, which shows the code is still
 * there, not that it runs.
 */
class UsbGrabberWindowContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val service = file("java/info/dvkr/screenstream/overlay/PreviewWindowService.kt").readText()
    private val singleActivity = file("java/info/dvkr/screenstream/SingleActivity.kt").readText()

    // The window's code, in whichever files of the overlay package it lives.
    private val overlay = file("java/info/dvkr/screenstream/overlay").listFiles()!!.filter { it.extension == "kt" }.sortedBy { it.name }
        .joinToString("\n") { it.readText() }

    private val manifestService: Element = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file("AndroidManifest.xml")).documentElement
        .getElementsByTagName("service").let { list -> (0 until list.length).map { list.item(it) as Element } }
        .single { it.getAttribute("android:name") == "info.dvkr.screenstream.overlay.PreviewWindowService" }

    private fun assertIn(source: String, vararg fragments: String) = fragments.forEach { assertTrue(it in source, "Missing: $it") }

    @Test
    fun theWindowsPlaceIsKeptUnderTheSameKeysAndDefaults() {
        assertEquals(
            listOf("USB_GRABBER_WINDOW_X", "USB_GRABBER_WINDOW_Y", "USB_GRABBER_WINDOW_WIDTH"),
            listOf(AppSettings.Key.USB_GRABBER_WINDOW_X, AppSettings.Key.USB_GRABBER_WINDOW_Y, AppSettings.Key.USB_GRABBER_WINDOW_WIDTH).map { it.name }
        )
        assertEquals(listOf(-1, -1, -1), AppSettings.Data().let { listOf(it.usbGrabberWindowX, it.usbGrabberWindowY, it.usbGrabberWindowWidth) })
        // Corrected in 1.12.0: the place is saved and read with the area it was left in (UsbGrabberWindowPlacementTest). Saved as x, y
        // and width alone it was applied in whatever area the window was built in, and opened from the landscape full screen the window
        // did not come back where it was left - a defect.
        assertIn(
            service,
            "savedPlace = UsbGrabberWindowPlacement.savedPlace(settings)",
            "override fun onPlaced(place: FloatingWindowPlace) = savePlace(place)",
            "appSettings.updateData { UsbGrabberWindowPlacement.withPlace(this, place) }"
        )
    }

    // The grabber's own window, not any other subclass of the frame. Where the top-end corner is: FloatingWindowGeometryTest.
    @Test
    fun everyBoundsComesFromThePlacementWithTheSameCornerMarginAndMinimum() {
        // Corrected in 1.12.0: every bounds, the first open's included, comes from the window's placement in the area it is in
        // (FloatingWindowPlacementTest). Placed once in the area it was built in and then carried along, a window opened from the
        // landscape full screen did not come back where it was left - a defect.
        assertIn(
            file("java/info/dvkr/screenstream/overlay/FloatingWindowFrame.kt").readText(),
            "private val placement = FloatingWindowPlacement(savedPlace)",
            "placement.bounds(geometry, aspectRatio, margin, initialCorner)",
            "private val margin = (MARGIN_DP * density).roundToInt()",
            "MARGIN_DP = 16F", "MIN_SHORT_SIDE_DP = 96F"
        )
        assertIn(
            file("java/info/dvkr/screenstream/overlay/PreviewWindowView.kt").readText(),
            "windowTitle = \"UsbGrabberWindow\"",
            "initialCorner = FloatingWindowCorner.TOP_END",
            "defaultAspectRatio = FloatingWindowGeometry.DEFAULT_ASPECT_RATIO"
        )
    }

    @Test
    fun theWindowStaysOutOfTheSystemBarsAndTheCutout() = assertIn(
        overlay,
        "getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())",
        "fitInsetsTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()",
        "\"UsbGrabberWindow\""
    )

    @Test
    fun theWindowKeepsItsControlsAndItsTapWithoutAPicture() = assertIn(
        overlay,
        "R.drawable.fullscreen_24px, R.string.app_usb_grabber_preview_full_screen",
        "R.drawable.close_24px, R.string.app_usb_grabber_window_close",
        "R.drawable.resize_corner_24px, R.string.app_usb_grabber_window_resize",
        "if (current.needsAccess) listener.onFullScreen() else listener.onRetry()",
        "ViewConfiguration.get(context).scaledTouchSlop",
        "isQuickScaleEnabled = false"
    )

    @Test
    fun theServiceKeepsItsNotificationAndItsType() {
        assertEquals("connectedDevice", manifestService.getAttribute("android:foregroundServiceType"))
        assertEquals("false", manifestService.getAttribute("android:exported"))
        assertIn(
            service,
            "NOTIFICATION_ID = 401",
            "CHANNEL_WINDOW = \"info.dvkr.screenstream.NOTIFICATION_CHANNEL_USB_GRABBER_WINDOW\"",
            "ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE",
            "ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(), foregroundServiceType)"
        )
    }

    @Test
    fun aRevokedOverlayPermissionClosesTheWindow() = assertIn(
        service,
        "PERMISSION_CHECK_INTERVAL = 2.seconds",
        "delay(PERMISSION_CHECK_INTERVAL)",
        "if (Settings.canDrawOverlays(this@PreviewWindowService).not())",
        "closeAndStop(\"PermissionRevoked\")"
    )

    @Test
    fun fullScreenTakesOverThroughTheSameExtra() {
        assertEquals("info.dvkr.screenstream.EXTRA_OPEN_USB_GRABBER_PREVIEW", SingleActivity.EXTRA_OPEN_USB_GRABBER_PREVIEW)
        assertIn(service, ".putExtra(SingleActivity.EXTRA_OPEN_USB_GRABBER_PREVIEW, true)", "HANDOVER_GRACE = 3.seconds")
        assertIn(singleActivity, "intent?.getBooleanExtra(EXTRA_OPEN_USB_GRABBER_PREVIEW, false) == true", "usbGrabberPreviewViewModel.openFullScreen()")
    }
}
