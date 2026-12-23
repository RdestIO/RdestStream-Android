package info.dvkr.screenstream.identity

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.update.AppUpdateApi
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.upload.UploadApi
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ServerClientsHeadersTest {

    private val id = "3f0b6c1e-8a51-4d0e-9f3a-2c7d5b9e1a42"
    private val headers = AppHeaders(AppIdentity("1.11.0", 41, 30, "11", "Bullitt", "S62 Pro").headers(), pairedServer = { "http://127.0.0.1" }) { id }
    private val expected = mapOf(
        "x-rdest-app-version" to "1.11.0", "x-rdest-app-version-code" to "41", "x-rdest-install-id" to id,
        "x-rdest-android-sdk" to "30", "x-rdest-android-release" to "11", "x-rdest-device-model" to "Bullitt S62 Pro"
    )
    private val server = TestHttpServer { r ->
        when {
            r.target.endsWith("/app/download") -> TestResponse(body = "abc".encodeToByteArray(), contentType = "application/octet-stream")
            r.target.contains("/devices/me/uploads/") ->
                TestResponse(body = """{"id":"u1","status":"uploading","received_bytes":0,"size_bytes":1}""".encodeToByteArray())
            else -> TestResponse()
        }
    }

    private fun assertHeaders(target: String) {
        val r = server.requests.single()
        assertEquals(target, r.target)
        expected.forEach { (name, value) -> assertEquals(value, r.headers[name], name) }
    }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() = server.close()

    @Test fun thePairingClientSendsTheHeaders() = runBlocking {
        PairingApi(headers, ServerUrlPolicy(allowHttp = true)).getState(server.baseUrl, "t")
        assertHeaders("/api/v1/devices/me/state")
    }

    @Test fun theUploadClientSendsTheHeaders() = runBlocking {
        UploadApi(headers, ServerUrlPolicy(allowHttp = true)).service(server.baseUrl, "t").status("u1")
        assertHeaders("/api/v1/devices/me/uploads/u1")
    }

    @Test fun theUpdateMetadataClientSendsTheHeaders() = runBlocking {
        AppUpdateApi(headers, ServerUrlPolicy(allowHttp = true)).getAppUpdate(server.baseUrl)
        assertHeaders("/api/v1/app")
    }

    @Test fun theUpdateDownloadClientSendsTheHeadersWithoutRange() = runBlocking {
        val apk = File.createTempFile("update", ".apk").apply { deleteOnExit() }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", AppUpdateApi(headers, ServerUrlPolicy(allowHttp = true)).downloadApk(server.baseUrl, apk, 3L) {})
        assertHeaders("/api/v1/app/download")
        assertNull(server.requests.single().headers["range"])
    }
}
