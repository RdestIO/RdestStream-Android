package info.dvkr.screenstream.pairing

import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.webrtc.settings.WebRtcSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PairingWriterTest {

    /** Each store writes only while [writes] is true, as a store whose key cannot be used. */
    private class FakePairing(var writes: Boolean = true) : PairingSettings {
        override val data = MutableStateFlow(PairingSettings.Data())
        override val loaded = MutableStateFlow(true)
        override suspend fun updateData(transform: PairingSettings.Data.() -> PairingSettings.Data): Boolean =
            writes.also { if (it) data.value = data.value.transform() }
    }

    private class FakeRtsp(var writes: Boolean = true) : RtspSettings {
        override val data = MutableStateFlow(RtspSettings.Data())
        override val loaded = MutableStateFlow(true)
        override suspend fun updateData(transform: RtspSettings.Data.() -> RtspSettings.Data): Boolean =
            writes.also { if (it) data.value = data.value.transform() }
    }

    private class FakeWebRtc(var writes: Boolean = true) : WebRtcSettings {
        override val data = MutableStateFlow(WebRtcSettings.Data())
        override suspend fun updateData(transform: WebRtcSettings.Data.() -> WebRtcSettings.Data): Boolean =
            writes.also { if (it) data.value = data.value.transform() }
    }

    private val pairing = FakePairing()
    private val rtsp = FakeRtsp()
    private val webRtc = FakeWebRtc()
    private val writer = PairingWriter(pairing, rtsp, webRtc)

    private val server = "https://stream.example.com"
    private val plain = "rtsp://s-7f3a2b:SECRET-SECRET-SECRET@rtc.example.com:8554/s-7f3a2b"
    private val encrypted = "rtsps://s-7f3a2b:SECRET-SECRET-SECRET@rtc.example.com:8322/s-7f3a2b"

    private val json = Json { ignoreUnknownKeys = true }

    /** The server's stream object (docs/integration.md of the server), decoded with [PairingApi]'s settings. */
    private fun stream(rtspsUrl: String = encrypted): PairedStream = json.decodeFromString(
        """{"id": "st-1", "name": "Camera", "path": "s-7f3a2b", "kind": "device", "comment": "", "rtsp_url": "$plain",
            "rtsps_url": "$rtspsUrl", "whip_url": "https://rtc.example.com/s-7f3a2b/whip", "publish_username": "s-7f3a2b",
            "publish_password": "SECRET-SECRET-SECRET", "record_enabled": false}"""
    )

    private val response = PairResponse(deviceToken = "DEVICE-TOKEN-1", stream = stream())

    private fun assertUnpaired() {
        assertEquals("", pairing.data.value.deviceToken)
        assertEquals(RtspSettings.Default.SERVER_ADDRESS, rtsp.data.value.serverAddress)
        assertEquals(WebRtcSettings.Default.WHIP_URL, webRtc.data.value.whipUrl)
        assertEquals(WebRtcSettings.Default.PASSWORD, webRtc.data.value.password)
    }

    @Test fun withEveryStoreWrittenTheDeviceIsPairedAndBothModulesConfigured() = runBlocking {
        writer.save(server, response)
        assertEquals("DEVICE-TOKEN-1", pairing.data.value.deviceToken)
        assertEquals(server, pairing.data.value.serverBaseUrl)
        assertEquals(encrypted, rtsp.data.value.serverAddress)
        assertEquals(RtspSettings.Values.Mode.CLIENT, rtsp.data.value.mode)
        assertEquals(response.stream.whipUrl, webRtc.data.value.whipUrl)
    }

    // The address comes from the server's rtsps_url as it is: its host and port, not rtsp_url's.
    @Test fun theServersRtspsAddressIsStoredVerbatim() = runBlocking {
        val elsewhere = "rtsps://s-7f3a2b:SECRET-SECRET-SECRET@media.example.net:9443/s-7f3a2b"
        writer.save(server, response.copy(stream = stream(rtspsUrl = elsewhere)))
        assertEquals(elsewhere, rtsp.data.value.serverAddress)

        rtsp.data.value = RtspSettings.Data()
        assertTrue(writer.refresh(stream(rtspsUrl = elsewhere)))
        assertEquals(elsewhere, rtsp.data.value.serverAddress)
    }

    // An instance without RTSPS: the device pairs and WebRTC is configured; the RTSP module gets no address, never the plain one.
    @Test fun withoutAnRtspsAddressNoRtspAddressIsStored() = runBlocking {
        writer.save(server, response.copy(stream = stream(rtspsUrl = "")))
        assertEquals("DEVICE-TOKEN-1", pairing.data.value.deviceToken)
        assertEquals("https://rtc.example.com/s-7f3a2b/whip", webRtc.data.value.whipUrl)
        assertEquals(RtspSettings.Default.SERVER_ADDRESS, rtsp.data.value.serverAddress)
        assertFalse(rtsp.data.value.serverAddress.contains("rtc.example.com"))
        assertFalse(rtsp.data.value.serverAddress.contains("SECRET"))
    }

    // The plain `rtsp://` address an earlier version stored is replaced by the next refresh, with or without an RTSPS address.
    @Test fun aRefreshReplacesAStaleRtspAddress() = runBlocking {
        val elsewhere = "rtsps://s-7f3a2b:SECRET-SECRET-SECRET@media.example.net:9443/s-7f3a2b"
        rtsp.data.value = RtspSettings.Data(serverAddress = plain)
        assertTrue(writer.refresh(stream(rtspsUrl = elsewhere)))
        assertEquals(elsewhere, rtsp.data.value.serverAddress)

        rtsp.data.value = RtspSettings.Data(serverAddress = plain)
        assertTrue(writer.refresh(stream(rtspsUrl = "")))
        assertEquals(RtspSettings.Default.SERVER_ADDRESS, rtsp.data.value.serverAddress)
    }

    // Only an rtsps:// address is taken from rtsps_url (the scheme in any case); another value counts as no RTSPS, on pairing and on refresh.
    @Test fun anRtspsUrlWithAnotherSchemeIsNotStored() = runBlocking {
        listOf(plain, "http://rtc.example.com/s-7f3a2b", "rtc.example.com:8322/s-7f3a2b", "rtspsx://rtc.example.com/s-7f3a2b").forEach { other ->
            writer.save(server, response.copy(stream = stream(rtspsUrl = other)))
            assertEquals(RtspSettings.Default.SERVER_ADDRESS, rtsp.data.value.serverAddress, other)

            rtsp.data.value = RtspSettings.Data(serverAddress = encrypted)
            assertTrue(writer.refresh(stream(rtspsUrl = other)))
            assertEquals(RtspSettings.Default.SERVER_ADDRESS, rtsp.data.value.serverAddress, other)
        }
        val upper = "RTSPS://s-7f3a2b:SECRET-SECRET-SECRET@rtc.example.com:8322/s-7f3a2b"
        assertTrue(writer.refresh(stream(rtspsUrl = upper)))
        assertEquals(upper, rtsp.data.value.serverAddress)
    }

    // RTSPS media goes over TCP: pairing and refresh write TCP, low-latency mode or not (the writer no longer reads it).
    @Test fun pairingWritesTcpForRtsps() = runBlocking {
        rtsp.data.value = RtspSettings.Data(clientProtocol = RtspSettings.Values.ProtocolPolicy.UDP)
        writer.save(server, response)
        assertEquals(RtspSettings.Values.ProtocolPolicy.TCP, rtsp.data.value.clientProtocol)

        rtsp.data.value = rtsp.data.value.copy(clientProtocol = RtspSettings.Values.ProtocolPolicy.UDP)
        assertTrue(writer.refresh(stream()))
        assertEquals(RtspSettings.Values.ProtocolPolicy.TCP, rtsp.data.value.clientProtocol)
    }

    // Nothing reads rtsp_url, so a server may leave it out.
    @Test fun aStreamObjectWithoutRtspUrlPairs() = runBlocking {
        val withoutRtspUrl: PairedStream = json.decodeFromString(
            """{"id": "st-1", "name": "Camera", "path": "s-7f3a2b", "rtsps_url": "$encrypted", "whip_url": "https://rtc.example.com/s-7f3a2b/whip",
                "publish_username": "s-7f3a2b", "publish_password": "SECRET-SECRET-SECRET"}"""
        )
        writer.save(server, response.copy(stream = withoutRtspUrl))
        assertEquals(encrypted, rtsp.data.value.serverAddress)
    }

    // No stored setting, switch or settings row can turn the paired address back into plain RTSP.
    @Test fun noSettingChoosesPlainRtsp() {
        val root = listOf(File("."), File("..")).first { File(it, "settings.gradle.kts").isFile }
        val names = listOf("encryptionEnabled", "ENCRYPTION_ENABLED", "EncryptionModeRow", "app_pref_encryption")
        val hits = root.listFiles { file -> file.isDirectory }.orEmpty().flatMap { module ->
            File(module, "src/main").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml") }.toList()
        }.flatMap { file -> names.filter { it in file.readText() }.map { "${file.relativeTo(root)}: $it" } }
        assertEquals(emptyList(), hits.sorted())
    }

    // The typed address becomes a known server only with the token the server returned.
    @Test fun aRefusedPinStoresNothing() = runBlocking {
        assertFailsWith<PairingApiError.PinNotFound> { writer.pair(server) { throw PairingApiError.PinNotFound() } }
        assertEquals(PairingSettings.Data(), pairing.data.value)
        assertEquals(RtspSettings.Data(), rtsp.data.value)
    }

    @Test fun anAcceptedPinStoresTheAddressWithTheToken() = runBlocking {
        assertEquals(response, writer.pair(server) { response })
        assertEquals(server, pairing.data.value.serverBaseUrl)
        assertEquals("DEVICE-TOKEN-1", pairing.data.value.deviceToken)
    }

    @Test fun aPairingStoreThatCannotSealFailsTheSaveAndNothingIsConfigured() = runBlocking {
        pairing.writes = false
        assertFailsWith<PairingApiError.NotStored> { writer.save(server, response) }
        assertUnpaired()
        assertEquals(PairingSettings.Default.SERVER_BASE_URL, pairing.data.value.serverBaseUrl)
    }

    @Test fun anRtspStoreThatCannotSealUndoesThePairing() = runBlocking {
        rtsp.writes = false
        assertFailsWith<PairingApiError.NotStored> { writer.save(server, response) }
        assertUnpaired()
    }

    @Test fun aWebRtcStoreThatCannotSealUndoesThePairingAndTheRtspAddress() = runBlocking {
        webRtc.writes = false
        assertFailsWith<PairingApiError.NotStored> { writer.save(server, response) }
        assertUnpaired()
    }

    @Test fun aRefreshThatCannotBeStoredReportsIt() = runBlocking {
        writer.save(server, response)
        webRtc.writes = false
        assertFalse(writer.refresh(response.stream.copy(publishPassword = "SECRET-SECRET-OTHER")))
        rtsp.writes = false
        webRtc.writes = true
        assertFalse(writer.refresh(response.stream))
        rtsp.writes = true
        assertTrue(writer.refresh(response.stream.copy(name = "Renamed")))
        assertEquals("Renamed", pairing.data.value.streamName)
    }

    @Test fun clearingReportsAStoreItCouldNotWrite() = runBlocking {
        writer.save(server, response)
        pairing.writes = false
        assertFalse(writer.clear())
        pairing.writes = true
        assertTrue(writer.clear())
        assertUnpaired()
    }
}
