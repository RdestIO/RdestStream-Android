package info.dvkr.screenstream.identity

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.update.AppUpdateApi
import info.dvkr.screenstream.upload.TestLogger
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AppHeadersRedirectTest {

    private val id = "3f0b6c1e-8a51-4d0e-9f3a-2c7d5b9e1a42"
    private val headers = AppHeaders(AppIdentity("1.11.0", 41, 30, "11", "Bullitt", "S62 Pro").headers(), pairedServer = { "http://127.0.0.1" }) { id }
    private val expected = mapOf(
        "x-rdest-app-version" to "1.11.0", "x-rdest-app-version-code" to "41", "x-rdest-install-id" to id,
        "x-rdest-android-sdk" to "30", "x-rdest-android-release" to "11", "x-rdest-device-model" to "Bullitt S62 Pro"
    )
    private val target = TestHttpServer { TestResponse(body = "abc".encodeToByteArray(), contentType = "application/octet-stream") }

    private fun RecordedRequest.appHeaders(): Map<String, String> = headers.filterKeys { it.startsWith("x-rdest-") }

    /** The update server answers the download with a 302 to [location] on [target]; returns what [target] received. */
    private fun downloadThroughRedirect(location: String): Map<String, String> = runBlocking {
        TestHttpServer { TestResponse(status = 302, headers = listOf("Location" to location)) }.use { server ->
            val apk = File.createTempFile("update", ".apk").apply { deleteOnExit() }
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", AppUpdateApi(headers, ServerUrlPolicy(allowHttp = true)).downloadApk(server.baseUrl, apk, 3L) {})
            assertEquals(expected, server.requests.single().appHeaders())
        }
        val request = target.requests.single()
        assertEquals("/api/v1/app/download", request.target)
        request.appHeaders()
    }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() = target.close()

    @Test fun aRedirectToAnotherHostCarriesNoAppHeaders() {
        val received = downloadThroughRedirect("${target.baseUrl.replace("127.0.0.1", "localhost")}/api/v1/app/download")
        assertEquals(emptyMap(), received)
    }

    @Test fun aRedirectToAnotherPortOnTheSameHostKeepsTheAppHeaders() {
        val received = downloadThroughRedirect("${target.baseUrl}/api/v1/app/download")
        assertEquals(expected, received)
    }
}
