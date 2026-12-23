package info.dvkr.screenstream.viewer

import info.dvkr.screenstream.pairing.PairingSettings
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamRowsTest {

    private val pl = Locale.forLanguageTag("pl")
    private val server = "https://stream.example.com"
    private val unpaired = PairingSettings.Data()
    private fun s(id: String, name: String, online: Boolean = false, reason: String? = null, kind: String = "device") =
        ViewerStream(id, name, "p-$id", kind, online, reason, TeamRef("t", "Alfa"))

    @Test fun liveStreamsComeFirstThenAlphabetically() = assertEquals(listOf("lis", "Łania", "Ala", "Zebra", "Źrebię", "Żuraw"),
        StreamRows.build(listOf(s("1", "Żuraw"), s("2", "Łania", online = true), s("3", "Zebra"), s("4", "lis", online = true), s("5", "Ala"), s("6", "Źrebię")),
            server, unpaired, pl).map { it.name })

    @Test fun equalNamesKeepAStableOrder() = assertEquals(listOf("a", "b"), StreamRows.build(listOf(s("b", "Dron"), s("a", "Dron")), server, unpaired, pl).map { it.id })

    @Test fun thisDeviceIsMarkedByIdOrPath() {
        val byId = PairingSettings.Data(serverBaseUrl = server, deviceToken = "t", streamId = "2")
        val byPath = PairingSettings.Data(serverBaseUrl = "stream.example.com", deviceToken = "t", streamPath = "p-3")
        assertEquals(listOf("2"), StreamRows.build(listOf(s("2", "A"), s("3", "B")), server, byId, pl).filter { it.thisDevice }.map { it.id })
        assertEquals(listOf("3"), StreamRows.build(listOf(s("2", "A"), s("3", "B")), server, byPath, pl).filter { it.thisDevice }.map { it.id })
    }

    @Test fun anotherServersOrNoPairingMarksNothing() {
        val other = PairingSettings.Data(serverBaseUrl = "https://dev.example", deviceToken = "t", streamId = "2")
        val gone = PairingSettings.Data(serverBaseUrl = server, deviceToken = "", streamId = "2")
        listOf(other, gone).forEach { p -> assertTrue(StreamRows.build(listOf(s("2", "A")), server, p, pl).none { it.thisDevice }) }
    }

    @Test fun theStopReasonUsesThePanelsWords() {
        assertEquals(StopReasonText.DEVICE_STOP, StopReasonText.of("device_stop", "device")); assertEquals(StopReasonText.NO_SIGNAL, StopReasonText.of("no_signal", "device"))
        assertEquals(StopReasonText.NO_SIGNAL_EXTERNAL, StopReasonText.of("no_signal", "external")); assertNull(StopReasonText.of("foo", "device")); assertNull(StopReasonText.of(null, "device"))
        assertNull(StreamRows.build(listOf(s("1", "A", online = true, reason = "device_stop")), server, unpaired, pl).single().stopReason)
    }

    @Test fun everyCodeOfThePanelHasItsWords() {
        val codes = listOf("device_stop", "panel_stop", "system_stop", "usb_grabber_lost", "device_error", "unpaired", "no_signal")
        assertEquals(StopReasonText.entries - StopReasonText.NO_SIGNAL_EXTERNAL, codes.map { StopReasonText.of(it, "device") })
        assertEquals(StopReasonText.DEVICE_STOP, StopReasonText.of("device_stop", "external"))
    }

    // The list is keyed by id, and a repeated key would end the process together with the device's own broadcast.
    @Test fun aStreamListedTwiceIsShownOnce() = assertEquals(listOf("1", "2"),
        StreamRows.build(listOf(s("2", "B"), s("1", "A", online = true), s("2", "B"), s("1", "A", online = true)), server, unpaired, pl).map { it.id })

    @Test fun aRowCarriesTheStreamAsTheListShowsIt() = assertEquals(
        listOf(StreamRow("1", "Dron 2", "Alfa", true, null, false), StreamRow("2", "Kamera", null, false, StopReasonText.PANEL_STOP, false)),
        StreamRows.build(listOf(ViewerStream("2", "Kamera", "p-2", "device", false, "panel_stop", null), s("1", "Dron 2", online = true)), server, unpaired, pl)
    )
}
