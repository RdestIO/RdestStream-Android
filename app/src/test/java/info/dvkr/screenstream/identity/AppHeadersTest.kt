package info.dvkr.screenstream.identity

import info.dvkr.screenstream.identity.AppHeaderNames.ANDROID_RELEASE
import info.dvkr.screenstream.identity.AppHeaderNames.ANDROID_SDK
import info.dvkr.screenstream.identity.AppHeaderNames.APP_VERSION
import info.dvkr.screenstream.identity.AppHeaderNames.APP_VERSION_CODE
import info.dvkr.screenstream.identity.AppHeaderNames.DEVICE_MODEL
import info.dvkr.screenstream.identity.AppHeaderNames.INSTALL_ID
import info.dvkr.screenstream.upload.TestLogger
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppHeadersTest {

    private val fixed = listOf(APP_VERSION to "1.11.0", APP_VERSION_CODE to "41", ANDROID_SDK to "30", ANDROID_RELEASE to "11", DEVICE_MODEL to "Bullitt S62 Pro")
    private val id = "3f0b6c1e-8a51-4d0e-9f3a-2c7d5b9e1a42"

    // TestHttpServer listens on 127.0.0.1; the paired server is matched by host.
    private val paired: () -> String? = { "http://127.0.0.1" }

    private fun RecordedRequest.appHeaders(): Map<String, String> = headers.filterKeys { it.startsWith("x-rdest-") }

    private fun send(headers: AppHeaders, times: Int = 1): List<RecordedRequest> = runBlocking {
        TestHttpServer().use { server ->
            HttpClient(CIO) { headers.install(this) }.use { client -> repeat(times) { client.get("${server.baseUrl}/api/v1/app") } }
            server.requests
        }
    }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @Test fun everyRequestCarriesTheSixHeaders() {
        val requests = send(AppHeaders(fixed, pairedServer = paired) { id }, times = 2)
        assertEquals(2, requests.size)
        requests.forEach { r -> (fixed + (INSTALL_ID to id)).forEach { (name, value) -> assertEquals(value, r.headers[name.lowercase()], name) } }
    }
    @Test fun anUnpairedAppSendsNoAppHeaders() =
        assertEquals(emptyMap(), send(AppHeaders(fixed, pairedServer = { null }) { id }).single().appHeaders())

    @Test fun aServerOtherThanThePairedOneGetsNoAppHeaders() =
        assertEquals(emptyMap(), send(AppHeaders(fixed, pairedServer = { "https://stream.example.com" }) { id }).single().appHeaders())

    @Test fun thePairedServerIsMatchedByHostWhateverTheSchemeCaseOrPort() {
        listOf("http://127.0.0.1", "HTTP://127.0.0.1:1/", "127.0.0.1:8443").forEach { server ->
            val r = send(AppHeaders(fixed, pairedServer = { server }) { id }).single()
            assertEquals("41", r.headers["x-rdest-app-version-code"], server); assertEquals(id, r.headers["x-rdest-install-id"], server)
        }
    }

    // Read for each request: pairing and unpairing take effect without a new client.
    @Test fun thePairingIsReadForEachRequest() {
        var server: String? = null
        val headers = AppHeaders(fixed, pairedServer = { server }) { id }
        assertEquals(emptyMap(), send(headers).single().appHeaders())
        server = "http://127.0.0.1"
        assertEquals(id, send(headers).single().headers["x-rdest-install-id"])
        server = null
        assertEquals(emptyMap(), send(headers).single().appHeaders())
    }

    @Test fun aFailingInstallIdLeavesOnlyThatHeaderOut() {
        val r = send(AppHeaders(fixed, pairedServer = paired) { throw IOException("disk") }).single()
        assertNull(r.headers["x-rdest-install-id"]); assertEquals("41", r.headers["x-rdest-app-version-code"])
    }
    @Test fun aMissingOrBlankInstallIdLeavesOnlyThatHeaderOut() {
        listOf<String?>(null, " ").forEach { value ->
            val r = send(AppHeaders(fixed, pairedServer = paired) { value }).single()
            assertNull(r.headers["x-rdest-install-id"]); assertEquals("1.11.0", r.headers["x-rdest-app-version"])
        }
    }
    @Test fun aSlowInstallIdDoesNotHoldTheRequest() {
        val started = System.nanoTime()
        val r = send(AppHeaders(fixed, installIdTimeoutMs = 100, pairedServer = paired) { delay(10_000); id }).single()
        assertNull(r.headers["x-rdest-install-id"]); assertTrue(System.nanoTime() - started < 5_000_000_000L)
    }
    @Test fun aHeaderTheRequestAlreadyCarriesEndsWithOneValue() {
        val r = runBlocking {
            TestHttpServer().use { server ->
                HttpClient(CIO) { AppHeaders(fixed, pairedServer = paired) { id }.install(this) }.use { client ->
                    client.get("${server.baseUrl}/api/v1/app") { header(APP_VERSION, "0.0.1"); header(INSTALL_ID, "other") }
                }
                server.requests.single()
            }
        }
        assertEquals(mapOf("x-rdest-app-version" to "1.11.0", "x-rdest-install-id" to id), r.headers.filterKeys { it == "x-rdest-app-version" || it == "x-rdest-install-id" })
    }
    @Test fun theInstallIdStaysOutOfTheLog() {
        val lines = TestLogger.capture { send(AppHeaders(fixed, pairedServer = paired) { id }) }
        assertTrue(lines.any { "install id present=true" in it }, lines.toString())
        assertTrue(lines.none { id in it }, lines.toString())
    }
    @Test fun aValueThatIsNotACanonicalUuidIsNotSent() {
        listOf("not-a-uuid", id.uppercase(), "$id\r\nX-Other: 1").forEach { value ->
            val r = send(AppHeaders(fixed, pairedServer = paired) { value }).single()
            assertNull(r.headers["x-rdest-install-id"], value); assertEquals("41", r.headers["x-rdest-app-version-code"])
        }
    }
    @Test fun aFailingStoreLogsOneStackTraceThenAtMostOneLinePerTenMinutes() {
        var now = 0L
        val headers = AppHeaders(fixed, clock = { now }, pairedServer = paired) { throw IOException("disk") }
        val warnings = TestLogger.capture {
            listOf(0L, 1_000L, 599_999L, 600_000L, 1_199_999L, 1_200_000L).forEach { t -> now = t; send(headers) }
        }.filter { ".resolveInstallId@" in it }
        assertEquals(listOf(true, false, false), warnings.map { "\tat " in it })
        assertTrue(warnings.all { "java.io.IOException: disk" in it }, warnings.toString())
    }
}
