package info.dvkr.screenstream.rtsp.ui

import info.dvkr.screenstream.rtsp.R
import info.dvkr.screenstream.rtsp.internal.rtsp.RtspUrl
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.ui.main.mode.addressNotice
import java.io.File
import java.net.URISyntaxException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** The status line's notice about the publish address: no RTSPS address (the server's `rtsps_url` was empty), or one that cannot be read. */
class NoRtspsAddressTest {

    private companion object {
        private const val RTSPS = "rtsps://s-7f3a2b:SECRET-SECRET-SECRET@media.example.net:9443/s-7f3a2b"
        private const val CLIENT_MODE = "src/main/java/info/dvkr/screenstream/rtsp/ui/main/mode/ClientMode.kt"
        private const val STATUS_CARD = "src/main/java/info/dvkr/screenstream/rtsp/ui/main/cards/StatusCard.kt"
        private const val MAIN = "src/main/java/info/dvkr/screenstream/rtsp/ui/RtspMainScreenUI.kt"
    }

    private val none = RtspSettings.Data()
    private val paired = RtspSettings.Data(serverAddress = RTSPS)
    private val unreadable = RtspSettings.Data(serverAddressReadable = false)
    private val stopped = listOf(RtspClientStatus.IDLE, RtspClientStatus.ERROR)
    private val running = listOf(RtspClientStatus.STARTING, RtspClientStatus.ACTIVE, RtspClientStatus.RECONNECTING)

    private fun readModuleSource(relativePath: String): String {
        val candidates = listOf(File(relativePath), File("rtsp/$relativePath"), File("../rtsp/$relativePath"))
        val file = candidates.firstOrNull { it.isFile } ?: fail("cannot locate $relativePath from ${File("").absolutePath}")
        return file.readText()
    }

    // Holds before this change too: the default address is one nothing publishes to, so Start stays disabled.
    @Test fun theDefaultAddressCannotBePublishedTo() {
        assertFailsWith<URISyntaxException> { RtspUrl.parse(RtspSettings.Default.SERVER_ADDRESS) }
    }

    @Test fun withoutAnAddressTheStoppedStatusSaysRtspsIsNotAvailable() {
        stopped.forEach { assertEquals(R.string.rtsp_no_rtsps_address, addressNotice(loaded = true, it, none), "$it") }
        running.forEach { assertNull(addressNotice(loaded = true, it, none), "$it: a running stream keeps its status") }
        RtspClientStatus.entries.forEach { assertNull(addressNotice(loaded = true, it, paired), "$it with an address") }
    }

    // Before the store is read the address is the default on every device: no notice yet.
    @Test fun nothingIsSaidBeforeTheSettingsLoad() {
        RtspClientStatus.entries.forEach { status ->
            listOf(none, paired, unreadable).forEach { assertNull(addressNotice(loaded = false, status, it), "$status $it") }
        }
    }

    // The address exists but its Keystore key cannot be used now: say that, not that the server offers no RTSPS.
    @Test fun anUnreadableAddressIsNamedAsSuch() {
        stopped.forEach { assertEquals(R.string.rtsp_address_unreadable, addressNotice(loaded = true, it, unreadable), "$it") }
        running.forEach { assertNull(addressNotice(loaded = true, it, unreadable), "$it") }
    }

    // No Compose UI tests in this module: this pins the wiring by spelling.
    @Test fun theStatusCardShowsItForTheStoredSettings() {
        val clientMode = readModuleSource(CLIENT_MODE)
        assertTrue("addressNotice(settingsLoaded, clientStatus, settings)?.let { stringResource(it) }" in clientMode, "ClientMode")
        val statusCard = readModuleSource(STATUS_CARD)
        assertTrue("settingsLoaded = settingsLoaded," in statusCard && "settings = settings," in statusCard, "StatusCard passes them on")
        val statusCall = readModuleSource(MAIN).substringAfter("StatusCard(", "").substringBefore("modifier =")
        assertTrue("settingsLoaded = rtspSettingsLoaded.value," in statusCall && "settings = settings," in statusCall, "RtspMainScreenUI: $statusCall")
    }
}
